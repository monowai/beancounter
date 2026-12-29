package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.contracts.PerformanceResponse
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.merged
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.irr.GrowthRun
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.performance.cache.CachedSnapshot
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * Calculates portfolio performance using Time-Weighted Return (TWR).
 *
 * TWR neutralizes the impact of external cash flows (deposits/withdrawals)
 * to measure pure investment performance, following GIPS standards; the
 * [TwrBoundary] decides what counts as one.
 *
 * All calculations are performed in the portfolio's reference CURRENCY
 * (not the owner's base currency) using historical FX rates at each valuation date.
 */
@Service
class PerformanceService(
    private val valuer: ChartValuer,
    private val twrCalculator: TwrCalculator,
    private val aggregateComposer: AggregatePerformanceComposer,
    private val dateUtils: DateUtils
) {
    fun calculate(
        portfolio: Portfolio,
        months: Int = 12
    ): PerformanceResponse {
        val endDate = dateUtils.date
        val startDate = endDate.minusMonths(months.toLong())
        val own = valuer.own(portfolio, endDate)
        val valued = valuer.valued(own, startDate, endDate)
        val dates = valued.dates
        if (dates.isEmpty()) return PerformanceResponse(PerformanceData(portfolio.currency))
        val runs = valued.runs.map { (from, series) -> GrowthRun(dates.indexOfFirst { it >= from }, series.single()) }
        val growth =
            twrCalculator.calculateRuns(runs.map { GrowthRun(it.from, it.days.map(CachedSnapshot::toValuation)) })
        val told =
            valued.runs.mapIndexed { index, (_, series) ->
                val last = runs.getOrNull(index + 1)?.from ?: dates.size
                told(own, valued.charts[index].single(), series.single(), growth) { day ->
                    day in runs[index].from..<last && dates[day] in valued.shown
                }
            }
        return PerformanceResponse(
            told.last().copy(
                series = told.flatMap { it.series },
                leftOut = told.flatMap { it.leftOut }.merged()
            )
        )
    }

    /** What the days [isShown] of one run of a chart of [own] tell, given the [growth] of every day of the chart. */
    private fun told(
        own: ChartedPortfolio,
        chart: Chart,
        snapshots: List<CachedSnapshot>,
        growth: List<BigDecimal?>,
        isShown: (Int) -> Boolean
    ): PerformanceData {
        val tells = ChartDays(snapshots.map { ChartDay(it.holdsUnits, it.leftOutHeld, it.netContributions) })
        val part = part(chart, snapshots)
        val lines = IncomeLines(listOf(part), tells, isSinceStart = false)
        val shown = snapshots.indices.filter(isShown)
        return part.data.copy(
            firstTradeDate = own.readTransactions?.firstOrNull()?.tradeDate,
            series =
                shown.map { day ->
                    val growthOf1000 = growth[day].takeIf { tells.tellGrowth(day) }
                    val point = part.data.series[day]
                    point.copy(
                        growthOf1000 = growthOf1000,
                        cumulativeReturn =
                            growthOf1000
                                ?.divide(TwrCalculator.GROWTH_BASE, CUMULATIVE_RETURN_SCALE, RoundingMode.HALF_UP)
                                ?.subtract(BigDecimal.ONE),
                        netContributions = point.netContributions.takeIf { tells.tellMoney(day) },
                        cumulativeDividends = lines.dividends(day),
                        cumulativeIncome = lines.income(day)
                    )
                },
            leftOut = if (shown.isEmpty()) emptyList() else tells.naming(part.data.leftOut, shown),
            incomeLeftOut = if (shown.isEmpty()) emptyList() else lines.leftOutOn(snapshots.lastIndex)
        )
    }

    /** [snapshots] of [chart] as the points of a series, without growth. */
    private fun part(
        chart: Chart,
        snapshots: List<CachedSnapshot>
    ): ChartPart {
        val leftOut = chart.omitted.leftOut
        val assets = chart.own.assets
        val measured = assets.filterNot { it.isOutside }
        return ChartPart(
            PerformanceData(
                chart.own.portfolio.currency,
                snapshots.map { it.toPoint() },
                leftOut = (leftOut.map { it.asset } + assets.filter { it.isOutside }.map { it.asset }).merged()
            ),
            measured.filterNot { it.isCash }.mapNotNull { it.measuredFrom(leftOut) }.toMap(),
            measured.filter { it.isCash }.associate { it.id to it.first },
            leftOut.minOfOrNull { it.from }
        )
    }

    /** The day of the first of it that is not [leftOut]. */
    private fun ChartedAsset.measuredFrom(leftOut: List<LeftOutTime>): Pair<String, LocalDate>? {
        val without = leftOut.filter { it.assetId == id }
        val from =
            if (without.isEmpty()) {
                first
            } else {
                times.map { it.from }.find { from ->
                    without.none { it.covers(from) && it.next != from }
                }
            }
        return from?.let { id to it }
    }

    private fun CachedSnapshot.toPoint() =
        PerformanceDataPoint(
            date = valuationDate,
            growthOf1000 = null,
            marketValue = marketValue,
            netContributions = netContributions,
            cumulativeReturn = null,
            cumulativeDividends = cumulativeDividends,
            cumulativeIncome = cumulativeIncome,
            valueBeforeFlow = valueBeforeFlow,
            flowOnDay = externalCashFlow,
            holdsUnits = holdsUnits,
            growthValue = growthValue,
            measuredValue = measuredValue,
            isUnpaid = isUnpaid,
            isPaidInto = isPaidInto,
            leftOutHeld = leftOutHeld,
            incomeApart = incomeApart
        )

    /**
     * Aggregate per-portfolio TWR series into a single composite series in
     * `displayCurrency`, combined with chained sub-period AUM-weighted
     * composite per GIPS; see [AggregatePerformanceComposer].
     *
     * Every portfolio is valued on the days any of them is, so that each day adds up that day's values,
     * and in the display currency: a day's value at that day's rate, money paid in at the rate it moved.
     */
    fun aggregate(
        portfolios: List<Portfolio>,
        months: Int,
        displayCurrency: Currency
    ): AggregatedPerformanceResponse {
        if (portfolios.isEmpty()) {
            return AggregatedPerformanceResponse(AggregatedPerformanceData(displayCurrency))
        }
        val endDate = dateUtils.date
        val startDate = endDate.minusMonths(months.toLong())
        val valued = valuer.valuedTogether(portfolios.map { it.copy(currency = displayCurrency) }, startDate, endDate)
        val runs =
            valued.runs.zip(valued.charts) { (from, series), charts -> ChartRun(from, charts.zip(series, ::part)) }
        return aggregateComposer.composeRuns(runs, displayCurrency) { it in valued.shown }
    }

    companion object {
        private const val CUMULATIVE_RETURN_SCALE = 6
    }
}