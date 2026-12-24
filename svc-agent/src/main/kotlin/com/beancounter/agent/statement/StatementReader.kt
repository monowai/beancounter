package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import com.beancounter.agent.vision.UnreadableRead
import com.beancounter.agent.vision.withoutCodeFence
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.BcJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import tools.jackson.core.JacksonException
import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale

/** A model that answers an instruction about one page of a card statement with text. */
fun interface StatementModel {
    /**
     * @throws com.beancounter.agent.screenshot.VisionUnavailableException when the model cannot
     * be reached or answers nothing
     */
    fun read(
        instruction: String,
        page: StatementPage
    ): String
}

/** The file or the model's answer is not a card statement this reader can read. */
class UnreadableStatementException(
    message: String,
    cause: Throwable? = null
) : UnreadableRead(message, cause)

/**
 * Turns a card statement into a [StatementProposal]. The model copies what is printed;
 * the arithmetic that needs no reading stays here: whole dates, the card's last four
 * digits, a credit's sign, the check of a card against its printed total. Stateless: it
 * keeps neither the statement nor the reply, and logs neither.
 */
class StatementReader(
    private val model: StatementModel
) {
    /**
     * Each page read on its own, all at once, and joined in page order: a card that runs onto
     * the next page goes on there without its header, and is joined to the card before it.
     *
     * @throws UnreadableStatementException when the model's reply to a page is not a statement
     */
    fun read(document: StatementDocument): StatementProposal {
        val reply =
            joined(
                dated(
                    runBlockingTraced(Dispatchers.IO) {
                        document.pages.map { page -> async { replyTo(page) } }.awaitAll()
                    }
                )
            )
        if (reply.account == BANK_ACCOUNT) {
            throw UnreadableStatementException("This is a bank account statement: only card statements are read")
        }
        if (reply.cards.none { it.lines.isNotEmpty() }) {
            throw UnreadableStatementException("No card transactions were found in the statement")
        }
        return StatementProposal(
            issuer = reply.issuer?.trim()?.ifEmpty { null },
            statementDate = reply.statementDate,
            paymentDueDate = reply.paymentDueDate,
            currency = reply.currency?.uppercase(),
            cards = reply.cards.map { card(it, reply.statementDate) }
        )
    }

    private fun replyTo(page: StatementPage): Reply =
        try {
            BcJson.objectMapper.readValue(withoutCodeFence(model.read(INSTRUCTION, page)), Reply::class.java)
        } catch (e: JacksonException) {
            throw UnreadableStatementException("The statement could not be read as card transactions", e)
        }

    /**
     * Each line with no date dated by the date heading above it: the last date heading of the
     * page before, for a line at the top of a page, or the date of the line before it.
     */
    private fun dated(pages: List<Reply>): List<Reply> {
        var heading: String? = null
        return pages.map { page ->
            val cards =
                page.cards.map { card ->
                    card.copy(
                        lines =
                            card.lines.map { line ->
                                if (line.date.isNullOrBlank()) {
                                    line.copy(date = heading)
                                } else {
                                    line.also { heading = it.date }
                                }
                            }
                    )
                }
            heading = page.lastDate ?: heading
            page.copy(cards = cards)
        }
    }

    /**
     * The pages' replies as one: the first value each page gives, and each card's lines in order.
     * A card is known by its last four digits, so one printed in full on one page and masked on
     * the next is one card.
     */
    private fun joined(pages: List<Reply>) =
        Reply(
            account = pages.firstNotNullOfOrNull { it.account },
            issuer = pages.firstNotNullOfOrNull { it.issuer },
            statementDate = pages.firstNotNullOfOrNull { it.statementDate },
            paymentDueDate = pages.firstNotNullOfOrNull { it.paymentDueDate },
            currency = pages.firstNotNullOfOrNull { it.currency },
            cards =
                pages.flatMap { it.cards }.fold(emptyList()) { cards, card ->
                    val last = cards.lastOrNull()
                    if (last != null &&
                        (
                            card.cardNumber == null ||
                                (lastFour(card) ?: card.cardNumber) == (lastFour(last) ?: last.cardNumber)
                        )
                    ) {
                        cards.dropLast(1) +
                            last.copy(
                                subTotal = card.subTotal ?: last.subTotal,
                                previousBalance = last.previousBalance ?: card.previousBalance,
                                payments = last.payments + card.payments,
                                total = card.total ?: last.total,
                                lines = last.lines + card.lines
                            )
                    } else {
                        cards + card
                    }
                }
        )

    private fun card(
        card: CardReply,
        statementDate: LocalDate?
    ): StatementCard {
        val lines = card.lines.map { line(it, statementDate) }
        val total = card.total?.let(PrintedBalance::of)
        return StatementCard(
            lastFour = lastFour(card),
            subTotal = card.subTotal?.let(PrintedNumber::parse),
            total = total,
            difference =
                total?.let {
                    PrintedBalance
                        .closing(
                            card.previousBalance,
                            card.payments,
                            lines
                        )?.subtract(it)
                },
            lines = lines
        )
    }

    private fun lastFour(card: CardReply): String? = card.cardNumber?.let(StatementScrubber::lastFour)

    private fun line(
        line: LineReply,
        statementDate: LocalDate?
    ): StatementLine {
        val amount = line.amount?.let(PrintedNumber::parse)
        // An image is read whole: a number the model copies into a description is masked here.
        val description = StatementScrubber.numbersMasked(line.description).trim()
        return StatementLine(
            date = line.date?.let { dateOf(it.trim(), statementDate) },
            printedDate = line.date,
            description = description,
            merchantKey = MerchantKey.of(description),
            amount = amount?.abs(),
            credit = line.credit || PrintedBalance.isCredit(line.amount, amount),
            foreignCurrency = line.foreignCurrency?.uppercase(),
            foreignAmount = line.foreignAmount?.let(PrintedNumber::parse)
        )
    }

    /**
     * [printed] as a whole date: as it is when it carries its year, else in [statementDate]'s
     * year, or the year before when its month comes after the statement's month (a December
     * line on a January statement). Null when it is neither.
     */
    private fun dateOf(
        printed: String,
        statementDate: LocalDate?
    ): LocalDate? =
        parsed { LocalDate.parse(printed) }
            ?: parsed { LocalDate.parse(printed, DAY_MONTH_YEAR) }
            ?: statementDate?.let { statement ->
                parsed { MonthDay.parse(printed, DAY_MONTH) }?.let { dayMonth ->
                    dayMonth.atYear(if (dayMonth.month > statement.month) statement.year - 1 else statement.year)
                }
            }

    private fun <T> parsed(parse: () -> T): T? =
        try {
            parse()
        } catch (_: DateTimeParseException) {
            null
        }

    private data class Reply(
        val account: String? = null,
        val issuer: String? = null,
        val statementDate: LocalDate? = null,
        val paymentDueDate: LocalDate? = null,
        val currency: String? = null,
        val lastDate: String? = null,
        val cards: List<CardReply> = emptyList()
    )

    private data class CardReply(
        val cardNumber: String? = null,
        val subTotal: String? = null,
        val previousBalance: String? = null,
        val payments: List<String> = emptyList(),
        val total: String? = null,
        val lines: List<LineReply> = emptyList()
    )

    private data class LineReply(
        val date: String? = null,
        val description: String = "",
        val amount: String? = null,
        val credit: Boolean = false,
        val foreignCurrency: String? = null,
        val foreignAmount: String? = null
    )

    companion object {
        private const val BANK_ACCOUNT = "bank"
        private val DAY_MONTH: DateTimeFormatter = printed("d MMM")
        private val DAY_MONTH_YEAR: DateTimeFormatter = printed("d MMM uuuu")

        private fun printed(pattern: String): DateTimeFormatter =
            DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern).toFormatter(Locale.ENGLISH)

        val INSTRUCTION =
            """
            You read one page of a credit card statement. It may hold several cards. Reply with JSON only, in this shape:
            {"account": "card" | "bank" | null, "issuer": string | null, "statementDate": "YYYY-MM-DD" | null, "paymentDueDate": "YYYY-MM-DD" | null,
             "currency": string | null, "lastDate": string | null,
             "cards": [{"cardNumber": string | null, "previousBalance": string | null, "payments": [string],
                        "subTotal": string | null, "total": string | null,
                        "lines": [{"date": string, "description": string, "amount": string, "credit": boolean,
                                   "foreignCurrency": string | null, "foreignAmount": string | null}]}]}
            account is "card" when the page is from a credit card statement, "bank" when it is from a bank account (a current, savings or deposit account), and null when the page does not show which.
            issuer is the bank's name. currency is the ISO 4217 code of the amounts charged, for example "SGD" for S$.
            One card for each card account on the page, in the order shown. cardNumber is the card number as shown: a page of text shows it masked, XXXX and the last four digits.
            A page may start with transactions that carry on a card from an earlier page, before any card heading: give them as a card with no cardNumber.
            subTotal is the printed total of that card's new transactions, not its balance or the amount due; leave it out when the page does not print it.
            previousBalance is the balance the card starts from, as printed, with "CR" when it is printed as a credit.
            payments is the amount of each payment printed between the previous balance and the first new transaction, such as an autopay, a transfer or an offset with points, as printed. Leave it out when there is none. A credit printed after the transactions, such as a cashback, a refund or a fee reversal, is a line and never a payment.
            total is the card's closing balance, printed after its last transaction, with "CR" when it is printed as a credit. It is not the sub-total, and not the grand total of all the cards.
            A page that only ends a card from an earlier page, with its total and no transaction, gives that total as a card with no cardNumber and no lines.
            Any other page with no transactions gives no cards.
            One line for each new transaction of the card, in the order shown: purchases, refunds, fees and interest, and every charge or credit printed after the sub-total or at the top of the page.
            Never a line for the previous balance, a payment to the card, an autopay, a sub-total or a total.
            date is the transaction date exactly as printed, for example "15 OCT". Where lines are grouped under a date heading, a line's date is its heading's date.
            lastDate is the last date heading printed on the page, as printed, even when no transaction follows it on this page. A line at the top of the page, before any date heading, has no date. description is the merchant text as printed on that line, on one line.
            amount is the amount charged in the statement's currency, as printed. credit is true when it is printed as a credit, for example with "CR".
            A charge made in another currency prints that currency and amount under it: foreignCurrency is its ISO 4217 code, for example "USD" for "U. S. DOLLAR", and foreignAmount the amount in it.
            Leave out the card holder's name, address and anything else that is not asked for.
            Give every number as a string, copied exactly as printed. Never calculate, round or guess a number.
            Keep the reply short: leave out a field the statement does not show, and leave out credit when it is false.
            """.trimIndent()
    }
}