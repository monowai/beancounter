package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.contracts.PerformanceResponse
import com.beancounter.common.model.Currency
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.irr.ValuationSnapshot
import com.beancounter.position.performance.cache.CachedSnapshot
import com.beancounter.position.performance.cache.Omitted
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

/** Whether there ever was anything beside what growth leaves out. */
private fun List<CachedSnapshot>.isMeasured() = lastOrNull()?.leftOut.isNullOrEmpty() || any { it.holdsUnits }

private fun PerformanceData.withoutContributions() = copy(series = series.map { it.copy(netContributions = null) })

/** This with what is not known of its income left out of the two lines. */
private fun PerformanceData.withIncomeLines(): PerformanceData {
    val lines = IncomeLines(listOf(this), isSinceStart = false)
    return copy(
        series =
            series.mapIndexed { day, point ->
                point.copy(cumulativeDividends = lines.dividends(day), cumulativeIncome = lines.income(day))
            },
        incomeLeftOut = lines.leftOut
    )
}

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
        val startDate = endDate.minusMonths(months.toLong())
        val chart = chart(portfolio, startDate, endDate)
        val (valued, shown) = valued(listOf(chart), startDate)
        val data = response(chart, valued.single()) { it in shown }.withIncomeLines()
        // Nothing beside what is left out: what was paid in for that is not known, so neither is anything here.
        return PerformanceResponse(if (valued.single().isMeasured()) data else data.withoutContributions())
    }

    /**
     * What a chart of [portfolio] from [startDate] to [endDate] takes. Its trns are only read when the cached
     * snapshots do not open on [startDate]: an earlier one has the prices of an earlier day.
     *
     * [also] is what it leaves out as other portfolios of a combined chart do.
     */
    private fun chart(
        portfolio: Portfolio,
        startDate: LocalDate,
        endDate: LocalDate,
        also: Omitted = Omitted(),
        read: History? = null
    ): Chart {
        val cached = snapshotCache.fresh(portfolio, endDate, also)
        val dates = cached.filter { it.charted && !it.valuationDate.isBefore(startDate) }.map { it.valuationDate }
        if (dates.firstOrNull() == startDate) return Chart(portfolio, dates, cached, also, read)
        val history = read ?: history(portfolio)
        val own =
            if (history.transactions.isEmpty()) {
                emptyList()
            } else {
                replayer.valuationDates(
                    history.transactions,
                    startDate,
                    endDate,
                    (history.omitted + also).leftOut
                )
            }
        return Chart(portfolio, own, cached, also, history)
    }

    private fun history(portfolio: Portfolio): History {
        val transactions = inputs.transactions(portfolio)
        return History(
            transactions,
            Omitted(
                replayer.leftOut(portfolio, transactions),
                replayer.withoutIncomeRate(portfolio, transactions)
            ),
            replayer.assetIds(transactions),
            replayer.cashIds(transactions)
        )
    }

    /**
     * Every one of [charts] valued on the dates of them all and on the days between that growth turns on, with
     * the days to show; see [DaysBetween]. A chart without a date of its own has nothing to value.
     */
    private fun valued(
        charts: List<Chart>,
        startDate: LocalDate
    ): Pair<List<List<CachedSnapshot>>, Set<LocalDate>> {
        val dates = charts.flatMap { it.dates }.toSortedSet()
        val historyAssetIds = ConcurrentHashMap.newKeySet<String>()
        val onDates = concurrently(charts) { snapshots(it, dates, emptyList(), historyAssetIds) }
        val between = DaysBetween.toLookInto(onDates)
        val valued =
            if (between.isEmpty()) {
                onDates
            } else {
                concurrently(charts) { snapshots(it, dates, between, historyAssetIds) }
            }
        inputs.ensureAssetHistory(historyAssetIds, startDate)
        return valued to dates + DaysBetween.startsOf(valued)
    }

    /** [chart] valued on each of [dates], and of the days [between] them that are kept but not shown. */
    private fun snapshots(
        chart: Chart,
        dates: Set<LocalDate>,
        between: Collection<LocalDate>,
        historyAssetIds: MutableSet<String>
    ): List<CachedSnapshot> {
        val asked = dates + between
        val cached = chart.cached.associateBy { it.valuationDate }
        return when {
            chart.dates.isEmpty() -> {
                emptyList()
            }
            cached.keys.containsAll(asked) -> {
                chart.cached.on(asked)
            }
            else -> {
                val portfolio = chart.portfolio
                val history = chart.history ?: history(portfolio).also { chart.history = it }
                // The dates other charts asked for today stay, or each would throw out the other's.
                val all = (asked + cached.keys).sorted()
                log.debug("Cache MISS: portfolio={}, dates={}", portfolio.code, all.size)
                val prices = inputs.prices(portfolio, history.transactions, all, historyAssetIds)
                val omitted = history.omitted + chart.also
                val snapshots =
                    replayer.replay(portfolio, history.transactions, all, prices, omitted).map {
                        it.copy(
                            charted = it.valuationDate in dates || cached[it.valuationDate]?.charted == true,
                            assetIds = if (it.valuationDate == all.last()) history.assetIds else emptySet(),
                            cashIds = if (it.valuationDate == all.last()) history.cashIds else emptySet()
                        )
                    }
                snapshotCache.store(portfolio, snapshots, chart.also)
                snapshots.on(asked)
            }
        }
    }

    /** Those of these snapshots on [days]: one owes what any since the one before it did. */
    private fun List<CachedSnapshot>.on(days: Set<LocalDate>): List<CachedSnapshot> {
        var owes = false
        return mapNotNull { snapshot ->
            owes = owes || snapshot.owes
            if (snapshot.valuationDate in days) snapshot.copy(owes = owes).also { owes = false } else null
        }
    }

    /** One portfolio's part in a chart: when to value it, and what is at hand to do so. */
    private class Chart(
        val portfolio: Portfolio,
        val dates: List<LocalDate>,
        val cached: List<CachedSnapshot>,
        val also: Omitted,
        var history: History? = null
    ) {
        /** The portfolio's own; a chart has a history unless it is served from the cache. */
        val omitted: Omitted get() =
            history?.omitted ?: cached.last().let { last -> Omitted(last.leftOut, last.incomeApart.map { it.asset }) }
        val assetIds: Set<String> get() = history?.assetIds ?: cached.last().assetIds
        val cashIds: Set<String> get() = history?.cashIds ?: cached.last().cashIds

        /** Those of [assets] that are in this chart. An account in cash is not among the assets: any can have it. */
        fun heldOf(
            assets: List<LeftOut>,
            charts: List<Chart>
        ) = assets.filter { asset -> asset.assetId in assetIds || charts.none { asset.assetId in it.assetIds } }
    }

    /** A portfolio's trns, and the holdings that growth or income leaves out for what they do not say. */
    private class History(
        val transactions: List<Trn>,
        val omitted: Omitted,
        val assetIds: Set<String>,
        val cashIds: Set<String>
    )

    private fun response(
        chart: Chart,
        snapshots: List<CachedSnapshot>,
        isShown: (LocalDate) -> Boolean = { true }
    ): PerformanceData {
        val leftOut = snapshots.lastOrNull()?.leftOut.orEmpty()
        val series =
            twrCalculator
                .calculateSeries(snapshots.map { it.toValuation() })
                .map { growth -> growth.takeIf { snapshots.isMeasured() } }
        val dataPoints =
            snapshots
                .zip(series)
                .filter { (snapshot) ->
                    isShown(snapshot.valuationDate)
                }.map { (snapshot, growthOf1000) ->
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
                        cumulativeIncome = snapshot.cumulativeIncome,
                        valueBeforeFlow = snapshot.valueBeforeFlow,
                        flowOnDay = snapshot.externalCashFlow,
                        holdsUnits = snapshot.holdsUnits,
                        growthValue = snapshot.growthValue,
                        measuredValue = snapshot.measuredValue,
                        isUnpaid = snapshot.isUnpaid,
                        incomeApart = snapshot.incomeApart
                    )
                }
        return PerformanceData(
            chart.portfolio.currency,
            dataPoints,
            chart.history
                ?.transactions
                ?.firstOrNull()
                ?.tradeDate,
            leftOut,
            assetIds = chart.assetIds,
            cashIds = chart.cashIds
        )
    }

    /**
     * Aggregate per-portfolio TWR series into a single composite series in
     * `displayCurrency`, combined with chained sub-period AUM-weighted
     * composite per GIPS; see [AggregatePerformanceComposer].
     *
     * Every portfolio is valued on the days any of them is, so that each day adds up that day's values,
     * and in the display currency: a day's value at that day's rate, money paid in at the rate it moved.
     *
     * An asset whose cost is not known in one of them is left out of them all, as the total of them does. So is
     * one from the income lines, when something it earned in one of them has no rate.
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
        val own =
            concurrently(portfolios.map { it.copy(currency = displayCurrency) }) { chart(it, startDate, endDate) }
        val omitted = own.map { it.omitted }.reduce(Omitted::plus)
        val charts =
            if (omitted.isNothing) {
                own
            } else {
                concurrently(own) { chart ->
                    val also =
                        Omitted(
                            omitted.leftOut.filter { it.assetId in chart.assetIds },
                            chart.heldOf(omitted.incomeApart, own)
                        ) - chart.omitted
                    if (also.isNothing) chart else chart(chart.portfolio, startDate, endDate, also, chart.history)
                }
            }
        val (valued, shown) = valuedTogether(charts, startDate, endDate)
        val everyDay = charts.zip(valued) { chart, series -> chart.portfolio to response(chart, series) }
        return aggregateComposer.compose(everyDay, displayCurrency) { it in shown }
    }

    /** [valued], with what two of [charts] moved between them at a rate that is not known taken as never moved. */
    private fun valuedTogether(
        charts: List<Chart>,
        startDate: LocalDate,
        endDate: LocalDate
    ): Pair<List<List<CachedSnapshot>>, Set<LocalDate>> {
        val valued = valued(charts, startDate)
        val moved = valued.first.map { it.lastOrNull()?.unratedTransfers.orEmpty() }
        val inside =
            moved
                .flatten()
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        if (inside.isEmpty()) return valued
        val settled =
            concurrently(charts.zip(moved)) { (chart, own) ->
                val also = chart.also + Omitted(transfers = own intersect inside)
                if (also == chart.also) chart else chart(chart.portfolio, startDate, endDate, also, chart.history)
            }
        return valued(settled, startDate)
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