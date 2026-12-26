package com.beancounter.agent.statement

import java.math.BigDecimal

/**
 * Which way each line of an account moved its balance, from the balances printed: a page's text
 * does not tell which column an amount was in.
 */
internal object BalanceDirections {
    /** More lines than this under one printed balance are left as the model read them. */
    private const val MAX_SHARED = 12

    /**
     * [lines], oldest first, each going the way the printed balances say. A bank can print one
     * balance for several lines, so the lines up to each printed balance are settled together.
     */
    fun of(
        lines: List<BankLine>,
        opening: BigDecimal?
    ): List<BankLine> {
        val settled = mutableListOf<BankLine>()
        val waiting = mutableListOf<BankLine>()
        var running = opening
        lines.forEach { line ->
            waiting += line
            if (line.balance != null) {
                settled += settled(waiting, running?.let(line.balance::subtract))
                waiting.clear()
                running = line.balance
            }
        }
        return settled + waiting
    }

    /** What a line adds to the balance; one with no amount adds nothing. */
    fun moved(line: BankLine): BigDecimal =
        (line.amount ?: BigDecimal.ZERO).let { if (line.credit) it else it.negate() }

    /**
     * [lines] in the one set of directions that moves the balance by [change]. As the model read
     * them when that already does, or when none or several do. A line with no amount keeps its own
     * direction, as it moves nothing.
     */
    private fun settled(
        lines: List<BankLine>,
        change: BigDecimal?
    ): List<BankLine> {
        if (change == null || lines.size > MAX_SHARED || lines.sumOf(::moved).compareTo(change) == 0) {
            return lines
        }
        return (0 until (1 shl lines.size))
            .asSequence()
            .map { ways ->
                lines.mapIndexed { i, line ->
                    if (line.amount == null) line else line.copy(credit = ways shr i and 1 == 1)
                }
            }.filter { it.sumOf(::moved).compareTo(change) == 0 }
            .distinct()
            .take(2)
            .toList()
            .singleOrNull() ?: lines
    }
}