package com.beancounter.position.performance

import com.beancounter.common.contracts.Earned
import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.merged
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.performance.cache.CachedSnapshot
import java.math.BigDecimal
import java.time.LocalDate

/**
 * One portfolio's part in a chart that leaves out the same holdings on every day.
 *
 * @param days it valued on each date of the chart
 * @param leftOut what it leaves out, with what its owner keeps out of performance
 * @param measuredFrom the day from which there is something of each asset, or account in cash, that it measures
 * @param leftOutFrom the day from which there is something that it leaves out as its cost is not known
 */
class ChartPart(
    val days: List<CachedSnapshot>,
    val leftOut: List<LeftOut> = emptyList(),
    val measuredFrom: Map<String, LocalDate> = emptyMap(),
    val cashFrom: Map<String, LocalDate> = emptyMap(),
    val leftOutFrom: LocalDate? = null
)

/** The [parts] of a chart, which count from the day [from] on, until another of these does. */
class ChartRun(
    val from: LocalDate,
    val parts: List<ChartPart>
)

/**
 * The dividend and income lines of [parts], valued on the same days, together. From an entry in the charted time
 * on whose rate is not known its holding is left out of the line, so the line of the others stays known. In
 * several portfolios it is left out of all of them, as the totals do.
 *
 * @param isSinceStart whether the lines start with the chart, so what was earned before it does not matter
 */
internal class IncomeLines(
    parts: List<ChartPart>,
    private val chartDays: ChartDays,
    private val isSinceStart: Boolean
) {
    private val parts = parts.filter { it.days.isNotEmpty() }
    private val dates =
        this.parts
            .firstOrNull()
            ?.days
            .orEmpty()
            .map { it.valuationDate }
    private val dividendLine = Line({ it.cumulativeDividends }, { it.dividends })
    private val incomeLine = Line({ it.cumulativeIncome }, { it.income })

    /** What either line leaves out on [day]. */
    fun leftOutOn(day: Int): List<LeftOut> = (dividendLine.leftOutOn(day) + incomeLine.leftOutOn(day)).merged()

    fun dividends(day: Int): BigDecimal? = dividendLine.on(day)

    fun income(day: Int): BigDecimal? = incomeLine.on(day)

    private inner class Line(
        private val counted: (CachedSnapshot) -> BigDecimal?,
        private val apart: (IncomeApart) -> Earned
    ) {
        fun leftOutOn(day: Int): List<LeftOut> = parts.flatMap { unknownIn(it.days, day) }.merged()

        fun on(day: Int): BigDecimal? {
            val without = leftOutOn(day).map { it.assetId }.toSet()
            if (!isKnownOn(day, without)) return null
            val soFar = sumOn(day, without)
            return if (isSinceStart) soFar minusKnown sumOn(0, without) else soFar
        }

        /** With every holding and account so far left out, what was earned is not known. */
        private fun isKnownOn(
            day: Int,
            without: Set<String>
        ): Boolean {
            val date = dates[day]
            val leavesOut = without.isNotEmpty() || chartDays.heldLeftOutBy(day) || parts.any { it.leavesOutBy(date) }
            return !leavesOut ||
                parts.any { it.measuresBeside(without, date) } ||
                (0..day).any { sumOn(it, without)?.signum() != 0 }
        }

        private fun ChartPart.leavesOutBy(date: LocalDate) = leftOutFrom != null && leftOutFrom <= date

        private fun ChartPart.measuresBeside(
            without: Set<String>,
            date: LocalDate
        ): Boolean {
            val isCounted = { from: Map.Entry<String, LocalDate> -> from.value <= date && from.key !in without }
            return measuredFrom.any(isCounted) ||
                (cashFrom.any(isCounted) && days.any { it.valuationDate <= date && it.holdsUnits })
        }

        private fun unknownIn(
            series: List<CachedSnapshot>,
            day: Int
        ): List<LeftOut> {
            val before = if (isSinceStart) series.first().unrated() else emptyMap()
            return series[day]
                .incomeApart
                .filter { apart(it).unrated > (before[it.asset.assetId] ?: 0) }
                .map { it.asset }
        }

        private fun CachedSnapshot.unrated() = incomeApart.associate { it.asset.assetId to apart(it).unrated }

        private fun sumOn(
            day: Int,
            without: Set<String>
        ): BigDecimal? =
            parts
                .flatMap { part ->
                    val point = part.days[day]
                    point.incomeApart.filter { it.asset.assetId !in without }.map { apart(it).amount } + counted(point)
                }.sumKnown()
    }
}