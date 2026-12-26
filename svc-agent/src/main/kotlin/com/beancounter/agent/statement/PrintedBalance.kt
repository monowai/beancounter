package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import java.math.BigDecimal

/** Balances as a statement prints them, and what a card comes to from the lines read. */
object PrintedBalance {
    /** Printed after an amount that is a credit, in either case. */
    const val CREDIT_MARK = "CR"

    /** Printed after an amount that is a debit, or a balance that is overdrawn, in either case. */
    const val DEBIT_MARK = "DR"
    const val OVERDRAFT_MARK = "OD"

    /** The marks that make a bank account's balance money owed. */
    val OVERDRAWN_MARKS = listOf(DEBIT_MARK, OVERDRAFT_MARK)

    /**
     * A balance, negative when it prints one of [negativeMarks] or a minus sign. A card's is as
     * owed to the bank, so a credit is negative; a bank account's is the user's money.
     */
    fun of(
        printed: String,
        negativeMarks: List<String> = listOf(CREDIT_MARK)
    ): BigDecimal? {
        val amount = PrintedNumber.parse(printed) ?: return null
        return if (negativeMarks.any { marked(printed, it) }) amount.abs().negate() else amount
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
    ): Boolean = amount != null && (amount.signum() < 0 || marked(printed.orEmpty(), CREDIT_MARK))

    private fun marked(
        printed: String,
        mark: String
    ): Boolean = printed.trim().endsWith(mark, ignoreCase = true)

    /** What a line adds to the balance: a credit takes away, a line with no amount adds nothing. */
    private fun spend(line: StatementLine): BigDecimal =
        (line.amount ?: BigDecimal.ZERO).let { if (line.credit) it.negate() else it }
}