package com.beancounter.agent.screenshot

import com.beancounter.common.utils.BcJson
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import tools.jackson.core.JacksonException
import java.util.Base64

/**
 * DeepSeek's chat completions endpoint as a [VisionModel]. Spring AI's DeepSeek
 * module sends text only, so an image goes as an OpenAI-style `image_url` part.
 */
class DeepSeekVision(
    private val http: RestClient,
    private val apiKey: String,
    private val model: String
) : VisionModel {
    override fun read(
        instruction: String,
        screenshot: Screenshot
    ): String = ask(instruction, images = listOf(screenshot))

    /**
     * The model's answer to [instruction] about [text] and [images], each sent as its own
     * part. Asks twice when the first answer is only white space, which DeepSeek gives
     * now and then for the same image.
     */
    fun ask(
        instruction: String,
        text: String? = null,
        images: List<Screenshot> = emptyList()
    ): String {
        val parts = listOf(textPart(instruction)) + listOfNotNull(text?.let(::textPart)) + images.map(::imagePart)
        return answer(parts)
            .ifBlank {
                log.warn("Vision model {} answered with nothing; asking once more", model)
                answer(parts)
            }.ifBlank {
                throw VisionUnavailableException("The vision model answered with nothing")
            }
    }

    private fun answer(parts: List<Map<String, Any>>): String {
        val body =
            try {
                http
                    .post()
                    .uri("/chat/completions")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $apiKey")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(BcJson.objectMapper.writeValueAsString(request(parts)))
                    .retrieve()
                    .body(String::class.java)
            } catch (e: RestClientException) {
                throw unavailable(e)
            }
        return content(body) ?: throw VisionUnavailableException("The vision model gave no answer")
    }

    /**
     * The failure to report. A gateway that turns the key or model away is a configuration
     * fault, not an outage: it is logged with what the gateway objected to and marked refused.
     */
    private fun unavailable(e: RestClientException): VisionUnavailableException {
        if (e !is HttpClientErrorException || e.statusCode.value() !in REFUSALS) {
            return VisionUnavailableException("The vision model did not answer", e)
        }
        log.error(
            "Vision gateway refused model {} with {}: {}",
            model,
            e.statusCode.value(),
            e.responseBodyAsString.take(REFUSAL_BODY_CHARS)
        )
        return VisionUnavailableException("The vision gateway refused the request", e, refused = true)
    }

    private fun textPart(text: String): Map<String, Any> = mapOf("type" to "text", "text" to text)

    private fun imagePart(image: Screenshot): Map<String, Any> {
        val url = "data:${image.mediaType};base64,${Base64.getEncoder().encodeToString(image.bytes)}"
        return mapOf("type" to "image_url", "image_url" to mapOf("url" to url))
    }

    private fun request(parts: List<Map<String, Any>>): Map<String, Any> =
        mapOf(
            "model" to model,
            "temperature" to 0,
            "max_tokens" to MAX_TOKENS,
            "response_format" to mapOf("type" to "json_object"),
            "messages" to listOf(mapOf("role" to "user", "content" to parts))
        )

    private fun content(body: String?): String? =
        try {
            body
                ?.let { BcJson.objectMapper.readValue(it, Completion::class.java) }
                ?.choices
                ?.firstOrNull()
                ?.message
                ?.content
        } catch (e: JacksonException) {
            throw VisionUnavailableException("The vision model's answer was not understood", e)
        }

    private data class Completion(
        val choices: List<Choice> = emptyList()
    )

    private data class Choice(
        val message: Message? = null
    )

    private data class Message(
        val content: String? = null
    )

    private companion object {
        const val MAX_TOKENS = 8192

        /** Statuses with which a gateway turns away a key or a model it does not allow. */
        val REFUSALS = setOf(401, 403, 404)
        const val REFUSAL_BODY_CHARS = 300
        val log = LoggerFactory.getLogger(DeepSeekVision::class.java)
    }
}