package com.beancounter.position.performance

import com.beancounter.common.contracts.Earned
import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.merged
import com.beancounter.common.utils.sumKnown
import java.math.BigDecimal

/**
 * The dividend and income lines of [charts], valued on the same days, together. A holding with an entry in the
 * charted time whose rate is not known is left out of the line on every day, so the line of the others stays
 * known. In several portfolios it is left out of all of them, as the totals do.
 *
 * @param isSinceStart whether the lines start with the chart, so what was earned before it does not matter
 */
internal class IncomeLines(
    private val charts: List<PerformanceData>,
    private val isSinceStart: Boolean
) {
    private val days = charts.map { it.series }.filter { it.isNotEmpty() }
    private val dividendLine = Line({ it.cumulativeDividends }, { it.dividends })
    private val incomeLine = Line({ it.cumulativeIncome }, { it.income })

    /** What either line leaves out. */
    val leftOut: List<LeftOut> = (dividendLine.leftOut + incomeLine.leftOut).merged()

    fun dividends(day: Int): BigDecimal? = dividendLine.on(day)

    fun income(day: Int): BigDecimal? = incomeLine.on(day)

    private inner class Line(
        private val counted: (PerformanceDataPoint) -> BigDecimal?,
        private val apart: (IncomeApart) -> Earned
    ) {
        val leftOut: List<LeftOut> = days.flatMap(::unknownIn).merged()

        /** With every holding and account left out, what was earned is not known. */
        private val isKnown: Boolean by lazy {
            val without = (charts.flatMap { it.leftOut } + leftOut).map { it.assetId }.toSet()
            without.isEmpty() ||
                charts.any { chart -> chart.assetIds.any { it !in without } || chart.countsCashBeside(without) } ||
                days
                    .firstOrNull()
                    .orEmpty()
                    .indices
                    .any { sumOn(it)?.signum() != 0 }
        }

        private fun PerformanceData.countsCashBeside(without: Set<String>) =
            cashIds.any { it !in without } && series.any { it.holdsUnits }

        fun on(day: Int): BigDecimal? = if (isKnown) sumOn(day) else null

        private fun unknownIn(series: List<PerformanceDataPoint>): List<LeftOut> {
            val before = if (isSinceStart) series.first().unrated() else emptyMap()
            return series
                .last()
                .incomeApart
                .filter { apart(it).unrated > (before[it.asset.assetId] ?: 0) }
                .map { it.asset }
        }

        private fun PerformanceDataPoint.unrated() = incomeApart.associate { it.asset.assetId to apart(it).unrated }

        private fun sumOn(day: Int): BigDecimal? {
            val without = leftOut.map { it.assetId }.toSet()
            return days
                .flatMap { series ->
                    val point = series[day]
                    point.incomeApart.filter { it.asset.assetId !in without }.map { apart(it).amount } + counted(point)
                }.sumKnown()
        }
    }
}