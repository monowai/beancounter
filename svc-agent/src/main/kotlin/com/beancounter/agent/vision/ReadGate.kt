package com.beancounter.agent.vision

import com.beancounter.agent.TurnFailure
import com.beancounter.agent.TurnMetering
import com.beancounter.agent.config.AgentScopeAuthorizer
import com.beancounter.agent.conversation.ConversationOwner
import com.beancounter.agent.quota.TurnQuota
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

/**
 * What every uploaded file read by a model passes through: the caller's agent scope,
 * their quota, the file's size, and the model's failures as refusals. A read counts as
 * one turn for a metered caller, and only once it has been answered.
 */
@Component
class ReadGate(
    private val scopeAuthorizer: AgentScopeAuthorizer,
    private val turnMetering: TurnMetering,
    private val quota: TurnQuota,
    private val owner: ConversationOwner
) {
    /**
     * [reader] applied to the uploaded [file]'s bytes, for a caller allowed to have it read.
     * [subject] names what is read in the outage message, for example "screenshot".
     */
    fun <T> read(
        subject: String,
        file: MultipartFile,
        reader: (ByteArray) -> T
    ): T {
        val admitted = admit(file)
        return answer(subject, admitted.meter) { reader(admitted.bytes) }
    }

    /**
     * Every check made before a model is asked: the caller's agent scope, their quota, and
     * the [file]'s size. What passes is the file's bytes and who its read counts against.
     */
    fun admit(file: MultipartFile): Admitted {
        scopeAuthorizer.authorize()
        val meter = admit()
        return Admitted(bytesOf(file), meter)
    }

    /**
     * [reader]'s answer, its failures as refusals, counted against [meter] once answered.
     * Needs no request: it may run after the caller has gone.
     */
    fun <T> answer(
        subject: String,
        meter: String?,
        reader: () -> T
    ): T {
        val result = refusing(subject, reader)
        meter?.let(quota::spend)
        return result
    }

    /** [reader]'s result, with a file it cannot read or a model that fails it refused as the caller is told. */
    fun <T> refusing(
        subject: String,
        reader: () -> T
    ): T =
        try {
            reader()
        } catch (e: UnreadableRead) {
            throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, e.message, e)
        } catch (e: VisionUnavailableException) {
            throw if (e.refused) {
                ReadRefusal(HttpStatus.BAD_GATEWAY, VISION_REFUSED, READER_MISCONFIGURED, e)
            } else {
                ReadRefusal(HttpStatus.BAD_GATEWAY, VISION_UNAVAILABLE, "The $subject reader is unavailable", e)
            }
        }

    /**
     * The owner to count a model call against, or null for a caller with no quota.
     * Refused as a live agent turn is ([TurnMetering.refusalFor]): an unconfirmed email,
     * a caller an administrator disabled, or one with no turn left this week.
     */
    fun admit(): String? {
        val meter = if (scopeAuthorizer.unlimited()) null else owner.id()
        turnMetering.refusalFor(meter)?.let { code ->
            throw ReadRefusal(HttpStatus.valueOf(TurnFailure.statusFor(code)), code, TurnFailure.messageFor(code))
        }
        return meter
    }

    private fun bytesOf(file: MultipartFile): ByteArray =
        when {
            file.isEmpty -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "The file is empty")
            file.size > MAX_BYTES -> throw ResponseStatusException(
                HttpStatus.CONTENT_TOO_LARGE,
                "The file is larger than ${MAX_BYTES / MEGABYTE} MB"
            )
            else -> file.bytes
        }

    companion object {
        /** The gateway turned the vision call away: its key or model is not allowed. */
        const val VISION_REFUSED = "vision-refused"

        /** The vision model could not be reached or gave no answer. */
        const val VISION_UNAVAILABLE = "vision-unavailable"

        private const val READER_MISCONFIGURED =
            "The reader is not set up correctly, so nothing was read. Tell the administrator."
        private const val MEGABYTE = 1024 * 1024
        const val MAX_BYTES = 8 * MEGABYTE
    }
}

/** An upload the [ReadGate] let through: its [bytes], and the owner its read counts against, or null. */
class Admitted(
    val bytes: ByteArray,
    val meter: String?
)

/** A refused read, with the code the client shows its own words for. */
class ReadRefusal(
    status: HttpStatus,
    val code: String,
    message: String,
    cause: Throwable? = null
) : ResponseStatusException(status, message, cause)

/**
 * A refusal with its reason: `code` is the stable code the client maps to its own words,
 * `message` the server's. Without this the default error body carries only the status
 * phrase ("Forbidden"). Ordered first: jar-common's GlobalExceptionHandler handles every
 * Throwable, and the first advice that can handle an exception is the one Spring asks.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class ReadRefusalAdvice {
    @ExceptionHandler(ReadRefusal::class)
    fun refused(e: ReadRefusal): ResponseEntity<Map<String, String?>> =
        ResponseEntity.status(e.statusCode).body(mapOf("code" to e.code, "message" to e.reason))
}