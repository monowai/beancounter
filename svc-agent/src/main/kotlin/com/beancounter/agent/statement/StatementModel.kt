package com.beancounter.agent.statement

import com.beancounter.agent.vision.VisionUnavailableException
import com.beancounter.agent.vision.withoutCodeFence
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.BcJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException

private val log = LoggerFactory.getLogger(StatementModel::class.java)

/** A model that answers an instruction about one page of a statement with text. */
fun interface StatementModel {
    /**
     * @throws com.beancounter.agent.vision.VisionUnavailableException when the model cannot
     * be reached or answers nothing
     */
    fun read(
        instruction: String,
        page: StatementPage
    ): String
}

/**
 * The model's reply to [instruction] about each page of [document], all asked at once, in page
 * order. One page that fails, fails the read: a statement short of a page would miss its lines.
 *
 * @throws UnreadableStatementException when a reply is not a [type], naming [what] was expected
 * @throws VisionUnavailableException when the model cannot be reached or answers nothing
 */
internal fun <T : Any> StatementModel.readPages(
    instruction: String,
    document: StatementDocument,
    type: Class<T>,
    what: String
): List<T> =
    runBlockingTraced(Dispatchers.IO) {
        document.pages
            .map { page ->
                async {
                    try {
                        BcJson.objectMapper.readValue(withoutCodeFence(read(instruction, page)), type)
                    } catch (e: JacksonException) {
                        throw UnreadableStatementException("The statement could not be read as $what", e)
                    }
                }
            }.awaitAll()
    }

/**
 * The model's reply to [instruction] about [question], sent as JSON; [none] when the reply cannot
 * be read or there is none, so that a suggestion that failed never loses the read.
 */
internal fun <T : Any> StatementModel.suggest(
    instruction: String,
    question: Any,
    none: T
): T {
    val asked = StatementPage.Text(BcJson.objectMapper.writeValueAsString(question))
    return try {
        // A reply of JSON null is no answer either.
        BcJson.objectMapper.readValue(withoutCodeFence(read(instruction, asked)), none.javaClass) ?: none
    } catch (e: JacksonException) {
        unanswered(e, none)
    } catch (e: VisionUnavailableException) {
        unanswered(e, none)
    }
}

private fun <T> unanswered(
    e: RuntimeException,
    none: T
): T {
    log.warn("The lines could not be classified; every one is left for the user: {}", e.javaClass.simpleName)
    return none
}