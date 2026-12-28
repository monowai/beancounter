package com.beancounter.agent.statement

import java.math.BigDecimal
import java.time.LocalDate

/**
 * What a card statement shows, as read by a model, or a card's transactions in an [UnbilledCsv].
 * A proposal: the caller shows its user each card with a [StatementCard.difference], and the user
 * confirms the lines before anything is recorded. A null field was not on the statement. Nothing
 * that names the card holder is here: no name, no address, no full card number.
 *
 * @property issuer the bank's name as printed
 * @property currency ISO code of the amounts charged
 * @property unbilled the card's transactions so far, before a statement is made of them; [statementDate]
 * is then the day they run to
 */
data class StatementProposal(
    val issuer: String? = null,
    val statementDate: LocalDate? = null,
    val paymentDueDate: LocalDate? = null,
    val currency: String? = null,
    val cards: List<StatementCard> = emptyList(),
    val unbilled: Boolean = false
) {
    /** This proposal with each card's lines passed through [change]. */
    fun mapLines(change: (StatementLine) -> StatementLine): StatementProposal =
        copy(cards = cards.map { card -> card.copy(lines = card.lines.map(change)) })
}

/**
 * One card's new transactions, and whether they come to the total the card prints.
 *
 * @property lastFour the last four digits of the card number
 * @property subTotal the printed total of the card's new transactions; fees and credits can be
 * printed after it, so the lines need not add up to it
 * @property total the card's printed closing balance, negative when it is in credit
 * @property read the closing balance the card comes to as read: its previous balance less payments
 * plus every line; null when it prints no previous balance
 */
data class StatementCard(
    val lastFour: String? = null,
    val subTotal: BigDecimal? = null,
    val total: BigDecimal? = null,
    val read: BigDecimal? = null,
    val lines: List<StatementLine> = emptyList()
) {
    /** [read] less [total]: zero when the card was read whole, null when either is missing. */
    val difference: BigDecimal?
        get() = total?.let { read?.subtract(it) }
}

/**
 * One transaction, numbers as printed.
 *
 * @property date the date in full: a statement prints a day and month, and the year is the
 * statement's, or the year before for a month after the statement's month; null when there is
 * no statement date or the printed date is not a day and month
 * @property printedDate the date as printed
 * @property description the merchant and whatever the bank prints beside it
 * @property amount what was charged, in the statement's currency, never negative
 * @property credit true for money back to the card, such as a refund
 * @property foreignCurrency ISO code of a charge made in another currency
 * @property foreignAmount the charge in [foreignCurrency], before conversion
 * @property merchantKey [description] without references, phone numbers or country ([MerchantKey])
 * @property merchant the business's usual name, when the model knew it
 * @property category the caller's category this spending belongs in, as the model suggests; null
 * when it could not tell or no category was given
 */
data class StatementLine(
    val date: LocalDate? = null,
    val printedDate: String? = null,
    val description: String = "",
    val amount: BigDecimal? = null,
    val credit: Boolean = false,
    val foreignCurrency: String? = null,
    val foreignAmount: BigDecimal? = null,
    val merchantKey: String = "",
    val merchant: String? = null,
    val category: String? = null
)