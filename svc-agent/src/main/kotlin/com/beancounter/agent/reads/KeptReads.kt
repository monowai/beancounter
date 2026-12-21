package com.beancounter.agent.reads

import com.beancounter.agent.vision.ReadGate
import com.beancounter.agent.vision.ReadRefusal
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** What a kept read answers its owner with now: an HTTP [status] and a JSON [body]. */
class ReadOutcome(
    val status: Int,
    val body: String
)

/**
 * Reads that run on in the server after the caller has gone (a phone that sleeps mid-read).
 * A read is kept pending, run off the request, and settled with what the synchronous read
 * would have answered. A read pending longer than `agent.reads.abandon-after` was lost to a
 * restart and answers as interrupted.
 */
@Component
class KeptReads(
    private val rows: AgentReadRepository,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    @Qualifier("keptReadScope") private val scope: CoroutineScope,
    @Value($$"${agent.reads.abandon-after:10m}") private val abandonAfter: Duration
) {
    private val log = LoggerFactory.getLogger(KeptReads::class.java)
    private val running = RunningReads()

    /**
     * Keeps a pending read of [subject] for [ownerId], runs [read] off the request, and
     * answers the read's id. An owner with [MAX_PENDING] reads running is refused: the
     * quota counts a read only once it is answered, so it cannot hold back a burst.
     * Resolve [ownerId] on the request thread: the lookup needs the caller's token.
     */
    fun start(
        ownerId: String,
        subject: String,
        read: () -> Any
    ): String {
        running.reserve(ownerId)
        try {
            val row =
                rows.save(
                    AgentRead(
                        ownerId = ownerId,
                        subject = subject,
                        status = ReadStatus.PENDING,
                        createdAt = clock.instant()
                    )
                )
            scope.launch {
                try {
                    val (status, outcome) = outcomeOf(read)
                    rows.settle(row.id, status, outcome.status, outcome.body)
                } finally {
                    running.release(ownerId)
                }
            }
            return row.id
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: Exception
        ) {
            running.release(ownerId)
            throw e
        }
    }

    private fun outcomeOf(read: () -> Any): Pair<ReadStatus, ReadOutcome> =
        try {
            ReadStatus.DONE to ReadOutcome(HttpStatus.OK.value(), objectMapper.writeValueAsString(read()))
        } catch (e: ReadRefusal) {
            ReadStatus.FAILED to refusal(e.statusCode.value(), mapOf(CODE to e.code, MESSAGE to e.reason))
        } catch (e: ResponseStatusException) {
            ReadStatus.FAILED to refusal(e.statusCode.value(), mapOf(MESSAGE to e.reason))
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: Exception
        ) {
            log.warn("Kept read failed: {}", e.javaClass.simpleName)
            ReadStatus.FAILED to unavailable("The read failed; share the file again")
        }

    /** The owner's read [id] as it stands, or null when it is not theirs or not kept. */
    fun find(
        ownerId: String,
        id: String
    ): ReadOutcome? {
        val row = rows.findByIdAndOwnerId(id, ownerId) ?: return null
        return when {
            row.status != ReadStatus.PENDING -> settledOutcome(row)
            row.createdAt.isBefore(clock.instant().minus(abandonAfter)) -> interrupted(row.id)
            else -> pending(row.id)
        }
    }

    // A settled row always holds both; one without is broken and is not answered as a success.
    private fun settledOutcome(row: AgentRead) =
        ReadOutcome(
            checkNotNull(row.httpStatus) { "Kept read ${row.id} is ${row.status} with no status" },
            checkNotNull(row.body) { "Kept read ${row.id} is ${row.status} with no body" }
        )

    // Settled as answered, so a read that ends after all cannot change the answer its owner was given.
    private fun interrupted(id: String): ReadOutcome {
        val outcome = unavailable(INTERRUPTED)
        rows.settle(id, ReadStatus.FAILED, outcome.status, outcome.body)
        return outcome
    }

    /** The 202 answer to a read still running. */
    fun pending(id: String): ReadOutcome =
        ReadOutcome(
            HttpStatus.ACCEPTED.value(),
            objectMapper.writeValueAsString(mapOf("id" to id, "status" to ReadStatus.PENDING.name))
        )

    /** True when the owner's read [id] was there to delete. */
    fun delete(
        ownerId: String,
        id: String
    ): Boolean = rows.deleteByIdAndOwnerId(id, ownerId) > 0

    /** Deletes reads kept longer than [age]; the count deleted. */
    fun purgeOlderThan(age: Duration): Int = rows.deleteCreatedBefore(clock.instant().minus(age))

    private fun unavailable(message: String) =
        refusal(HttpStatus.BAD_GATEWAY.value(), mapOf(CODE to ReadGate.VISION_UNAVAILABLE, MESSAGE to message))

    private fun refusal(
        status: Int,
        body: Map<String, String?>
    ) = ReadOutcome(status, objectMapper.writeValueAsString(body))

    companion object {
        const val INTERRUPTED = "The read was interrupted; share the file again"

        /** Reads one owner may have running at once, in one replica. */
        const val MAX_PENDING = 3

        /** The owner has [MAX_PENDING] reads running. */
        const val READS_PENDING = "reads-pending"
        private const val CODE = "code"
        private const val MESSAGE = "message"
    }
}

@Configuration
class KeptReadScopeConfig {
    // A failed read must not cancel the others; reads outlive their request, not the context.
    // Model calls block a thread each; a few at a time across every caller.
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(PARALLEL_READS) + CoroutineName("kept-read"))

    @Bean("keptReadScope")
    fun keptReadScope(): CoroutineScope = scope

    @PreDestroy
    fun shutdown() = scope.cancel()

    private companion object {
        const val PARALLEL_READS = 8
    }
}

/**
 * Reads running now, by owner: the work itself, not its rows, so deleting a read frees nothing
 * until its model call ends. Taken and given back atomically. Held in this instance: each
 * replica caps its own.
 */
internal class RunningReads {
    private val running = ConcurrentHashMap<String, Int>()

    /** Takes one of [ownerId]'s places, or refuses when all [KeptReads.MAX_PENDING] are taken. */
    fun reserve(ownerId: String) {
        var reserved = false
        running.compute(ownerId) { _, count ->
            val now = count ?: 0
            if (now < KeptReads.MAX_PENDING) {
                reserved = true
                now + 1
            } else {
                now
            }
        }
        if (!reserved) {
            throw ReadRefusal(
                HttpStatus.TOO_MANY_REQUESTS,
                KeptReads.READS_PENDING,
                "Wait for your other reads to finish"
            )
        }
    }

    /** Gives back one of [ownerId]'s places. */
    fun release(ownerId: String) {
        running.computeIfPresent(ownerId) { _, count -> if (count > 1) count - 1 else null }
    }
}