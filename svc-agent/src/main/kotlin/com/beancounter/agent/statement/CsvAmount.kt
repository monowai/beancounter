package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import java.math.BigDecimal

/**
 * An amount in a cell of a bank's CSV, which can print its currency before it and a space after its
 * sign: "SGD 4.50", "-$4.50", "- 4.50".
 */
internal object CsvAmount {
    private val BEFORE = Regex("""^([(+-]?)\s*${TransactionRow.BEFORE_AMOUNT}?\s*""")

    /** A comma before the cents ("4,50"): read as thousands it would be a hundred times too much. */
    private val DECIMAL_COMMA = Regex(""",\d{1,2}(?!\d)""")

    /** [text] as printed, signed; null when it is no amount, or is one with a decimal comma. */
    fun parse(text: String): BigDecimal? =
        text
            .takeUnless(DECIMAL_COMMA::containsMatchIn)
            ?.replace(BEFORE, "$1")
            ?.let(PrintedNumber::parse)

    /** Whether [text] is printed as a credit: with a minus sign, in brackets or marked `CR`. */
    fun isCredit(text: String): Boolean = PrintedBalance.isCredit(text, parse(text))
}