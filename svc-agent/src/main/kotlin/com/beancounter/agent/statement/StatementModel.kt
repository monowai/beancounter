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
 * A page that prints a transaction and comes back with nothing [found] is asked about once more.
 *
 * @throws UnreadableStatementException when a reply is not a [type], naming [what] was expected
 * @throws VisionUnavailableException when the model cannot be reached or answers nothing
 */
internal fun <T : Any> StatementModel.readPages(
    instruction: String,
    document: StatementDocument,
    type: Class<T>,
    what: String,
    found: (T) -> Boolean
): List<T> =
    runBlockingTraced(Dispatchers.IO) {
        document.pages
            .map { page ->
                async {
                    val reply = readPage(instruction, page, type, what)
                    if (isLost(page, reply, found)) {
                        log.warn("A page that prints transactions came back with none; asking once more")
                        readPage(instruction, page, type, what)
                    } else {
                        reply
                    }
                }
            }.awaitAll()
    }

private fun <T : Any> StatementModel.readPage(
    instruction: String,
    page: StatementPage,
    type: Class<T>,
    what: String
): T =
    try {
        BcJson.objectMapper.readValue(withoutCodeFence(read(instruction, page)), type)
    } catch (e: JacksonException) {
        throw UnreadableStatementException("The statement could not be read as $what", e)
    }

/**
 * Refuses the [replies] to [document]'s pages when one that prints a transaction still has nothing
 * [found]: its lines would be missing with no sign of it. An image has no text to tell by.
 *
 * @throws UnreadableStatementException when a page was lost
 */
internal fun <T : Any> refuseLostPage(
    document: StatementDocument,
    replies: List<T>,
    found: (T) -> Boolean
) {
    if (document.pages.zip(replies).any { (page, reply) -> isLost(page, reply, found) }) {
        throw UnreadableStatementException("A page of the statement could not be read. Try again.")
    }
}

private fun <T : Any> isLost(
    page: StatementPage,
    reply: T,
    found: (T) -> Boolean
): Boolean = page is StatementPage.Text && !found(reply) && TransactionRow.isIn(page.text)

/**
 * The model's reply to [instruction] about [question], sent as JSON.
 *
 * @throws UnreadableStatementException when the reply is not a [type], naming [what] was expected
 * @throws VisionUnavailableException when the model cannot be reached or answers nothing
 */
internal fun <T : Any> StatementModel.answer(
    instruction: String,
    question: Any,
    type: Class<T>,
    what: String
): T = readPage(instruction, asked(question), type, what)

private fun asked(question: Any) = StatementPage.Text(BcJson.objectMapper.writeValueAsString(question))

/**
 * The model's reply to [instruction] about [question], sent as JSON; [none] when the reply cannot
 * be read or there is none, so that a suggestion that failed never loses the read.
 */
internal fun <T : Any> StatementModel.suggest(
    instruction: String,
    question: Any,
    none: T
): T =
    try {
        // A reply of JSON null is no answer either.
        BcJson.objectMapper.readValue(withoutCodeFence(read(instruction, asked(question))), none.javaClass) ?: none
    } catch (e: JacksonException) {
        unanswered(e, none)
    } catch (e: VisionUnavailableException) {
        unanswered(e, none)
    }

private fun <T> unanswered(
    e: RuntimeException,
    none: T
): T {
    log.warn("The lines could not be classified; every one is left for the user: {}", e.javaClass.simpleName)
    return none
}