package com.beancounter.agent.screenshot

import com.beancounter.agent.AgentProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

/**
 * Reads an uploaded brokerage screenshot into a proposal. It writes nothing: the
 * caller shows the proposal to its user and sends what they confirm to svc-data.
 * Who may, and when it counts, is the [ReadGate]'s to say.
 */
@RestController
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
@RequestMapping("/agent/screenshot")
class ScreenshotController(
    private val reader: ScreenshotReader,
    private val gate: ReadGate
) {
    @ExceptionHandler(ReadRefusal::class)
    fun refused(e: ReadRefusal) = e.response()

    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun read(
        @RequestPart("file") file: MultipartFile
    ): ScreenshotProposal =
        gate.read("screenshot", file) { bytes ->
            try {
                reader.read(screenshot(bytes))
            } catch (e: UnreadableScreenshotException) {
                throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, e.message, e)
            }
        }

    /** The upload as a screenshot, its format taken from its bytes and not from the declared content type. */
    private fun screenshot(bytes: ByteArray): Screenshot {
        val format =
            ImageFormat.of(bytes)
                ?: throw ResponseStatusException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "Upload a PNG, JPEG, WebP or GIF image"
                )
        return Screenshot(bytes, format.mediaType)
    }
}