package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import java.math.BigDecimal

/** A card's balances as a statement prints them, and what a card comes to from the lines read. */
object PrintedBalance {
    /** Printed after an amount that is a credit, in either case. */
    const val CREDIT_MARK = "CR"

    /** A balance as owed to the bank: negative when it is printed as a credit. */
    fun of(printed: String): BigDecimal? {
        val amount = PrintedNumber.parse(printed)
        return if (isCredit(printed, amount)) amount?.abs()?.negate() else amount
    }

    /** [previous] less [payments] plus every line, or null with no previous balance to start from. */
    fun closing(
        previous: String?,
        payments: List<String>,
        lines: List<StatementLine>
    ): BigDecimal? {
        val opening = previous?.let(::of) ?: return null
        val paid = payments.mapNotNull(PrintedNumber::parse).sumOf { it.abs() }
        return opening - paid + lines.sumOf(::spend)
    }

    /** A credit printed as such: with a minus sign, or marked `CR`. */
    fun isCredit(
        printed: String?,
        amount: BigDecimal?
    ): Boolean =
        amount != null && (amount.signum() < 0 || printed.orEmpty().trim().endsWith(CREDIT_MARK, ignoreCase = true))

    /** What a line adds to the balance: a credit takes away, a line with no amount adds nothing. */
    private fun spend(line: StatementLine): BigDecimal =
        (line.amount ?: BigDecimal.ZERO).let { if (line.credit) it.negate() else it }
}