package com.beancounter.marketdata.cash.statement

import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Says which [AccountEntry] each statement line is: the same amount, the same way, within
 * [WINDOW_DAYS]. An entry a line is sure to be is that line's only; one the user has to choose or
 * check can be offered to several. An entry on a line's own date is taken before one near it,
 * whichever line comes first.
 */
internal object StatementMatcher {
    /** A bank can post a payment some days after the date it was entered with. */
    const val WINDOW_DAYS = 7L

    /** How many days off an entry may be, the line's own date first. */
    private val REACHES = listOf(0L, WINDOW_DAYS)

    /** Each of [lines] with what it matched, in the order given. */
    fun match(
        lines: List<ShownLine>,
        entries: List<AccountEntry>
    ): List<Matched> {
        val free = entries.toMutableList()
        val sure = mutableMapOf<ShownLine, Matched>()
        // An entry one line takes can leave another line only one to be, so go again until none is taken.
        do {
            val before = sure.size
            for (days in REACHES) {
                for (line in lines - sure.keys) {
                    val found = exact(line, free, days)?.takeIf { it.match != LineMatch.CHOOSE } ?: continue
                    sure[line] = found
                    free.removeAll(found.entries)
                }
            }
        } while (sure.size > before)
        return lines.map { line ->
            sure[line] ?: REACHES.firstNotNullOfOrNull { exact(line, free, it) } ?: unmatched(line, free)
        }
    }

    private fun exact(
        line: ShownLine,
        free: List<AccountEntry>,
        days: Long
    ): Matched? {
        val fits =
            free
                .filter { apart(line, it) <= days && it.moved.compareTo(signed(line.amount, line.credit)) == 0 }
                .sortedBy { apart(line, it) }
        val nearest = fits.firstOrNull() ?: return null
        return when {
            fits.all { it.settled } -> Matched(line, LineMatch.RECORDED, listOf(nearest))
            fits.size == 1 -> Matched(line, LineMatch.SETTLES, fits)
            else -> Matched(line, LineMatch.CHOOSE, fits)
        }
    }

    /** Pay beside a waiting payslip of another net is that payslip to correct, not new money. */
    private fun unmatched(
        line: ShownLine,
        free: List<AccountEntry>
    ): Matched {
        val payslips =
            if (line.salary && line.credit) {
                free.filter { it.payslip != null && !it.settled && apart(line, it) <= WINDOW_DAYS }
            } else {
                emptyList()
            }
        return Matched(line, if (payslips.isEmpty()) LineMatch.NEW else LineMatch.CHECK, payslips)
    }

    private fun apart(
        line: ShownLine,
        entry: AccountEntry
    ): Long = abs(ChronoUnit.DAYS.between(line.date, entry.date))

    data class Matched(
        val line: ShownLine,
        val match: LineMatch,
        val entries: List<AccountEntry>
    )
}