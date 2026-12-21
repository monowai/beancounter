package com.beancounter.agent.csv

import com.beancounter.agent.TurnFailure
import com.beancounter.agent.vision.ReadRefusal
import org.slf4j.LoggerFactory
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.http.HttpStatus
import org.springframework.web.client.RestClientException
import org.springframework.web.server.ResponseStatusException

/** A text model's answer to [system] about [user]. */
fun interface CsvMappingModel {
    fun ask(
        system: String,
        user: String
    ): String
}

/**
 * Suggests how a CSV maps onto Beancounter's columns from its header row and a few sample
 * rows. A reply that is not a mapping, or a model that fails, is [COULD_NOT_SUGGEST]; a provider
 * out of credit, rate limiting or too slow keeps its own [TurnFailure] code.
 */
class CsvMappingSuggester(
    private val model: CsvMappingModel
) {
    fun suggest(request: CsvMappingRequest): CsvMapping {
        validate(request)
        val reply = ask(request)
        return try {
            CsvMappingReply.parse(reply, request.headers.size)
        } catch (e: UnsuggestedMapping) {
            log.warn("The model's CSV mapping reply was refused: {}", e.message)
            throw couldNotSuggest(e)
        }
    }

    private fun ask(request: CsvMappingRequest): String =
        try {
            model.ask(CsvMappingPrompt.SYSTEM, CsvMappingPrompt.user(request.headers, request.samples))
        } catch (e: NonTransientAiException) {
            throw failed(e)
        } catch (e: TransientAiException) {
            throw failed(e)
        } catch (e: RestClientException) {
            throw failed(e)
        }

    private fun validate(request: CsvMappingRequest) {
        val headers = request.headers
        val bad =
            headers.isEmpty() ||
                headers.size > CsvMappingPrompt.MAX_COLUMNS ||
                headers.any { it == null } ||
                request.samples.size > CsvMappingPrompt.MAX_SAMPLE_ROWS ||
                request.samples.any { row -> row.size > CsvMappingPrompt.MAX_COLUMNS || row.any { it == null } }
        if (bad) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Send the header row and sample rows")
    }

    private fun failed(e: RuntimeException): ReadRefusal {
        val code = TurnFailure.classify(e)
        if (code !in KEPT) {
            log.warn("The CSV mapping model did not answer: {}", e.javaClass.simpleName)
            return couldNotSuggest(e)
        }
        return ReadRefusal(HttpStatus.valueOf(TurnFailure.statusFor(code)), code, TurnFailure.messageFor(code), e)
    }

    private fun couldNotSuggest(e: Throwable) =
        ReadRefusal(HttpStatus.BAD_GATEWAY, COULD_NOT_SUGGEST, COULD_NOT_SUGGEST_MESSAGE, e)

    companion object {
        /** No mapping could be suggested: the client lets its user map the columns. */
        const val COULD_NOT_SUGGEST = "could-not-suggest"
        const val COULD_NOT_SUGGEST_MESSAGE = "Could not suggest how this file maps. Map the columns yourself."

        private val KEPT = setOf(TurnFailure.PROVIDER_QUOTA, TurnFailure.PROVIDER_RATE, TurnFailure.PROVIDER_TIMEOUT)
        private val log = LoggerFactory.getLogger(CsvMappingSuggester::class.java)
    }
}