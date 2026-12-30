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
import com.beancounter.position.irr.GROWTH_BASE
import com.beancounter.position.performance.cache.CachedSnapshot
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.MathContext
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
        val chart = ComposedChart(runsOf(valued), isSinceStart = false) { it in valued.shown }
        return PerformanceResponse(
            PerformanceData(
                currency = portfolio.currency,
                series = chart.days.map(::toPoint),
                firstTradeDate =
                    own.readTransactions
                        ?.firstOrNull()
                        ?.tradeDate
                        .takeIf { chart.days.isNotEmpty() },
                leftOut = chart.leftOut,
                incomeLeftOut = chart.incomeLeftOut
            )
        )
    }

    private fun toPoint(day: ComposedDay) =
        PerformanceDataPoint(
            date = day.date,
            growthOf1000 = day.growth?.multiply(GROWTH_BASE, MathContext.DECIMAL128),
            marketValue = day.marketValue,
            netContributions = day.paidIn,
            cumulativeReturn =
                day.growth?.setScale(CUMULATIVE_RETURN_SCALE, RoundingMode.HALF_UP)?.subtract(BigDecimal.ONE),
            cumulativeDividends = day.dividends,
            cumulativeIncome = day.income
        )

    private fun runsOf(valued: Valued): List<ChartRun> =
        valued.runs.zip(valued.charts) { (from, series), charts -> ChartRun(from, charts.zip(series, ::part)) }

    /** [snapshots] of [chart] with what it measures. */
    private fun part(
        chart: Chart,
        snapshots: List<CachedSnapshot>
    ): ChartPart {
        val leftOut = chart.omitted.leftOut
        val assets = chart.own.assets
        val measured = assets.filterNot { it.isOutside }
        return ChartPart(
            snapshots,
            (leftOut.map { it.asset } + assets.filter { it.isOutside }.map { it.asset }).merged(),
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
        return aggregateComposer.compose(runsOf(valued), displayCurrency) { it in valued.shown }
    }

    companion object {
        private const val CUMULATIVE_RETURN_SCALE = 6
    }
}