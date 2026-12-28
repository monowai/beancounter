package com.beancounter.agent.statement

import com.beancounter.agent.statement.StatementScrubber.LAST_FOUR
import com.beancounter.agent.statement.StatementScrubber.MASK

/** What the lines above a CSV's columns say of the card. Null when they do not say, or say several. */
internal object CsvHeading {
    private val MASKED = Regex("""$MASK(\d{$LAST_FOUR})\b""")
    private val ENDING = Regex("""\bending(?: in| with)?[ :]*(\d{$LAST_FOUR})\b""", RegexOption.IGNORE_CASE)

    /** A currency by an amount, or alone in its cell: "ALL" and "TRY" are words elsewhere. */
    private val BY_AMOUNT = Regex("""\b(${TransactionRow.CURRENCY}) ?-?(?=\d)""")
    private val NAMED = Regex("""\b(${TransactionRow.CURRENCY})\b""")
    private val CURRENCY = Regex(TransactionRow.CURRENCY)

    fun lastFour(heading: List<String>): String? =
        heading
            .map(StatementScrubber::numbersMasked)
            .flatMap { cell -> listOf(MASKED, ENDING).flatMap { it.findAll(cell) } }
            .map { it.groupValues[1] }
            .toSet()
            .singleOrNull()

    /** The currency [heading] prints, else the one in the [names] of the amounts' columns: "Amount (SGD)". */
    fun currency(
        heading: List<String>,
        names: List<String>
    ): String? =
        (heading.flatMap(::ofHeading).toSet().singleOrNull())
            ?: names.flatMap { found(NAMED, it) }.toSet().singleOrNull()

    fun isCurrency(text: String): Boolean = CURRENCY.matches(text)

    private fun ofHeading(cell: String) = if (isCurrency(cell)) listOf(cell) else found(BY_AMOUNT, cell)

    private fun found(
        pattern: Regex,
        text: String
    ) = pattern.findAll(text).map { it.groupValues[1] }.toList()
}