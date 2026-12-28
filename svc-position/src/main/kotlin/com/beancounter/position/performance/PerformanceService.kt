package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.contracts.PerformanceResponse
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.irr.ValuationSnapshot
import com.beancounter.position.performance.cache.CachedSnapshot
import com.beancounter.position.performance.cache.PerformanceSnapshotCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * Calculates portfolio performance using Time-Weighted Return (TWR).
 *
 * TWR neutralizes the impact of external cash flows (deposits/withdrawals)
 * to measure pure investment performance, following GIPS standards; the
 * [TwrBoundary] decides what counts as one.
 *
 * All calculations are performed in the portfolio's reference CURRENCY
 * (not the owner's base currency) using historical FX rates at each valuation date.
 *
 * Prices and FX rates are pre-fetched in bulk by [PerformanceInputs] (2 HTTP calls
 * total) to avoid per-date round-trips that cause rate limiting.
 */
@Service
class PerformanceService(
    private val inputs: PerformanceInputs,
    private val replayer: SnapshotReplayer,
    private val snapshotCache: PerformanceSnapshotCache,
    private val twrCalculator: TwrCalculator,
    private val aggregateComposer: AggregatePerformanceComposer,
    private val dateUtils: DateUtils
) {
    fun calculate(
        portfolio: Portfolio,
        months: Int = 12
    ): PerformanceResponse {
        val endDate = dateUtils.date
        val chart = chart(portfolio, endDate.minusMonths(months.toLong()), endDate)
        return value(chart, chart.dates, historyAssetIds = null)
    }

    /**
     * What a chart of [portfolio] from [startDate] to [endDate] takes. Its trns are only read when the cached
     * snapshots do not open on [startDate]: an earlier one has the prices of an earlier day.
     */
    private fun chart(
        portfolio: Portfolio,
        startDate: LocalDate,
        endDate: LocalDate
    ): Chart {
        val cached = snapshotCache.fresh(portfolio, endDate)
        val dates = cached.map { it.valuationDate }.filterNot { it.isBefore(startDate) }
        if (dates.firstOrNull() == startDate) return Chart(portfolio, dates, cached)
        val transactions = inputs.transactions(portfolio)
        val own =
            if (transactions.isEmpty()) emptyList() else replayer.valuationDates(transactions, startDate, endDate)
        return Chart(portfolio, own, cached, transactions)
    }

    /**
     * [chart] valued on each of [dates], or an empty response when it has nothing to value.
     *
     * [historyAssetIds] collects the assets to nudge for price history instead of
     * nudging here, so [aggregate] can send one request for every portfolio. Null
     * nudges at once.
     */
    private fun value(
        chart: Chart,
        dates: List<LocalDate>,
        historyAssetIds: MutableSet<String>?
    ): PerformanceResponse {
        val portfolio = chart.portfolio
        val cached = chart.cached.associateBy { it.valuationDate }
        return when {
            chart.dates.isEmpty() -> {
                PerformanceResponse(PerformanceData(portfolio.currency, emptyList()))
            }
            cached.keys.containsAll(dates) -> {
                response(portfolio, dates.map(cached::getValue))
            }
            else -> {
                val transactions = chart.transactions ?: inputs.transactions(portfolio)
                // The dates other charts asked for today stay, or each would throw out the other's.
                val valued = (dates + cached.keys).distinct().sorted()
                log.debug("Cache MISS: portfolio={}, dates={}", portfolio.code, valued.size)
                val prices = inputs.prices(portfolio, transactions, valued, historyAssetIds)
                val snapshots = replayer.replay(portfolio, transactions, valued, prices)
                snapshotCache.store(portfolio, snapshots)
                val asked = dates.toSet()
                response(
                    portfolio,
                    snapshots.filter { it.valuationDate in asked },
                    transactions.firstOrNull()?.tradeDate
                )
            }
        }
    }

    /** One portfolio's part in a chart: when to value it, and what is at hand to do so. */
    private class Chart(
        val portfolio: Portfolio,
        val dates: List<LocalDate>,
        val cached: List<CachedSnapshot>,
        val transactions: List<Trn>? = null
    )

    private fun response(
        portfolio: Portfolio,
        snapshots: List<CachedSnapshot>,
        firstTradeDate: LocalDate? = null
    ): PerformanceResponse {
        val series =
            twrCalculator.calculateSeries(
                snapshots.map { it.toValuation() }
            )
        val dataPoints =
            snapshots.mapIndexed { index, snapshot ->
                val growthOf1000 = series[index]
                PerformanceDataPoint(
                    date = snapshot.valuationDate,
                    growthOf1000 = growthOf1000,
                    marketValue = snapshot.marketValue,
                    netContributions = snapshot.netContributions,
                    cumulativeReturn =
                        growthOf1000
                            ?.divide(TwrCalculator.GROWTH_BASE, CUMULATIVE_RETURN_SCALE, RoundingMode.HALF_UP)
                            ?.subtract(BigDecimal.ONE),
                    cumulativeDividends = snapshot.cumulativeDividends,
                    valueBeforeFlow = snapshot.valueBeforeFlow,
                    holdsUnits = snapshot.holdsUnits,
                    growthValue = snapshot.growthValue
                )
            }
        return PerformanceResponse(PerformanceData(portfolio.currency, dataPoints, firstTradeDate))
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
        val charts =
            concurrently(portfolios.map { it.copy(currency = displayCurrency) }) { chart(it, startDate, endDate) }
        val dates = charts.flatMap { it.dates }.distinct().sorted()
        val historyAssetIds = ConcurrentHashMap.newKeySet<String>()
        val perPortfolio = concurrently(charts) { it.portfolio to value(it, dates, historyAssetIds).data }
        inputs.ensureAssetHistory(historyAssetIds, startDate)
        return aggregateComposer.compose(perPortfolio, displayCurrency)
    }

    /**
     * [work] on each of [items], [AGGREGATE_CONCURRENCY] at a time, as the caller. One at a
     * time, a cold 18-portfolio wealth page ran over 100s on kauri and hit the 60s
     * bulk-price read timeout.
     */
    private fun <T, R> concurrently(
        items: List<T>,
        work: (T) -> R
    ): List<R> {
        val securityContext = SecurityContextHolder.getContext()
        val permits = Semaphore(AGGREGATE_CONCURRENCY)
        return runBlockingTraced(Dispatchers.IO) {
            items
                .map { item ->
                    async {
                        permits.withPermit {
                            SecurityContextHolder.setContext(securityContext)
                            try {
                                work(item)
                            } finally {
                                SecurityContextHolder.clearContext()
                            }
                        }
                    }
                }.awaitAll()
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(PerformanceService::class.java)

        private const val CUMULATIVE_RETURN_SCALE = 6

        // Portfolios calculated at once by [aggregate]. Each cold calculation makes bulk
        // price and FX calls to bc-data, whose 512m heap is the constraint.
        private const val AGGREGATE_CONCURRENCY = 4
    }
}