package com.beancounter.agent.statement

import com.beancounter.agent.statement.StatementScrubber.CENTS
import com.beancounter.agent.statement.StatementScrubber.LAST_FOUR
import com.beancounter.agent.statement.StatementScrubber.MARK
import com.beancounter.agent.statement.StatementScrubber.MASK
import com.beancounter.agent.statement.StatementScrubber.MONTH
import java.util.Currency

/**
 * Knows a line that can only be a transaction: a date, words that say what it was, and an amount
 * to end it. Stricter than [StatementScrubber.TRANSACTION], as a statement is refused on the
 * strength of it: a balance, a summary's row of figures and a sentence in the terms are not one.
 */
object TransactionRow {
    private val SUMMARY = Regex("""\b(?:BALANCE|STATEMENT|DUE|TOTAL|[BC]/F|FORWARD)\b""", RegexOption.IGNORE_CASE)
    private val ENDS_IN_AMOUNT = Regex("""$CENTS(?: ?(?i:$MARK)\b)?\s*$""")
    private val LETTER = Regex("""\p{L}""")
    internal val CURRENCY = Currency.getAvailableCurrencies().joinToString("|") { it.currencyCode }

    /** A currency as printed before an amount: its code, or a dollar sign as in "S$". */
    internal val BEFORE_AMOUNT = """(?:$CURRENCY|[A-Z]{0,2}\$)"""

    /** Letters that do not say what a line is for: a month, a masked number, or a currency or mark by an amount. */
    private val NOT_WORDS =
        Regex(
            """(?i:\b(?:$MONTH)\b)|$MASK\d{$LAST_FOUR}|\b$BEFORE_AMOUNT ?(?=\d)|(?<=\d) ?(?i:$MARK)\b"""
        )

    /** Whether any line of [text] is one. */
    fun isIn(text: String): Boolean = text.lines().any(::isRow)

    private fun isRow(line: String): Boolean =
        StatementScrubber.TRANSACTION.containsMatchIn(line) &&
            ENDS_IN_AMOUNT.containsMatchIn(line) &&
            !SUMMARY.containsMatchIn(line) &&
            LETTER.containsMatchIn(NOT_WORDS.replace(line, " "))
}