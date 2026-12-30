package com.beancounter.position.performance

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.merged
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.position.performance.cache.CachedSnapshot
import com.beancounter.position.performance.cache.Omitted
import com.beancounter.position.performance.cache.PerformanceSnapshotCache
import com.beancounter.position.valuation.runAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * Values the days of a chart: which ones, without which holdings, and from the cache where that has them.
 *
 * Prices and FX rates are pre-fetched in bulk by [PerformanceInputs] (2 HTTP calls
 * total) to avoid per-date round-trips that cause rate limiting.
 */
@Service
class ChartValuer(
    private val inputs: PerformanceInputs,
    private val replayer: SnapshotReplayer,
    private val snapshotCache: PerformanceSnapshotCache
) {
    /** [portfolio] as last charted on its own, or else as its trns, which are only then read, have it. */
    fun own(
        portfolio: Portfolio,
        endDate: LocalDate
    ): ChartedPortfolio {
        val cached = snapshotCache.fresh(portfolio, endDate)
        val last = cached.lastOrNull()
        if (last != null) return ChartedPortfolio(portfolio, last.assets, last.incomeApart.map { it.asset }, cached)
        val transactions = inputs.transactions(portfolio)
        return ChartedPortfolio(
            portfolio,
            replayer.assets(portfolio, transactions),
            replayer.withoutIncomeRate(portfolio, transactions),
            emptyList(),
            transactions
        )
    }

    /** The charts of [own] alone. */
    fun valued(
        own: ChartedPortfolio,
        startDate: LocalDate,
        endDate: LocalDate
    ): Valued = valued(charts(listOf(own), startDate, endDate), startDate)

    /**
     * Charts of [portfolios] together, where what two of them moved between them never came or went; see
     * [Valued.movedInside].
     */
    fun valuedTogether(
        portfolios: List<Portfolio>,
        startDate: LocalDate,
        endDate: LocalDate
    ): Valued {
        val runs = charts(concurrently(portfolios) { own(it, endDate) }, startDate, endDate)
        val valued = valued(runs, startDate)
        val inside = valued.movedInside()
        if (inside.all { it.isEmpty() }) return valued
        val settled =
            concurrently(
                runs
                    .first()
                    .second.indices
                    .toList()
            ) { portfolio ->
                val own = inside[portfolio]
                runs.map { (_, charts) ->
                    val chart = charts[portfolio]
                    if (own.isEmpty()) {
                        chart
                    } else {
                        chart(
                            chart.own,
                            startDate,
                            endDate,
                            chart.omitted.copy(transfers = own)
                        )
                    }
                }
            }
        return valued(runs.mapIndexed { run, (from) -> from to settled.map { it[run] } }, startDate)
    }

    /**
     * The runs of days from [startDate] to [endDate] that charts of [portfolios] together leave out the same
     * holdings on, each with its charts; see [leftOutBetween]. One from the income lines, when something it
     * earned in one of them has no rate, is left out of those of them all.
     */
    private fun charts(
        portfolios: List<ChartedPortfolio>,
        startDate: LocalDate,
        endDate: LocalDate
    ): List<Pair<LocalDate, List<Chart>>> {
        val apart = portfolios.flatMap { it.incomeApart }.merged()
        val runs = portfolios.map { it.assets }.leftOutBetween(startDate, endDate)
        // One portfolio after another, as all its charts can take the same read of its trns.
        val perPortfolio =
            concurrently(portfolios) { own ->
                val incomeApart = own.heldOf(apart, portfolios)
                runs.map { run ->
                    val leftOut = run.leftOut.filter { it.assetId in own.assetIds }
                    chart(own, startDate, endDate, Omitted(leftOut, incomeApart))
                }
            }
        return runs.mapIndexed { index, run -> run.from to perPortfolio.map { it[index] } }
    }

    /**
     * What a chart of [own] from [startDate] to [endDate] without what is [omitted] takes. Its trns are only read
     * when the cached snapshots do not open on [startDate]: an earlier one has the prices of an earlier day.
     */
    private fun chart(
        own: ChartedPortfolio,
        startDate: LocalDate,
        endDate: LocalDate,
        omitted: Omitted
    ): Chart {
        // The portfolio's own series is without what it leaves out at its end.
        val key = omitted.takeUnless { it == own.omittedOn(endDate) }
        val cached = if (key == null) own.cached else snapshotCache.fresh(own.portfolio, endDate, key)
        val charted = cached.filter { it.charted && !it.valuationDate.isBefore(startDate) }.map { it.valuationDate }
        val dates =
            if (charted.firstOrNull() == startDate) {
                charted
            } else {
                val transactions = transactionsOf(own)
                if (transactions.isEmpty()) {
                    emptyList()
                } else {
                    replayer.valuationDates(transactions, startDate, endDate, omitted.leftOut)
                }
            }
        return Chart(own, dates, cached, omitted, key)
    }

    private fun transactionsOf(own: ChartedPortfolio): List<Trn> =
        own.readTransactions ?: inputs.transactions(own.portfolio).also { own.readTransactions = it }

    /**
     * Every chart of every one of [runs] valued on the dates of them all and on the days between that growth turns
     * on, with the days to show; see [DaysBetween]. A chart without a date of its own has nothing to value.
     */
    private fun valued(
        runs: List<Pair<LocalDate, List<Chart>>>,
        startDate: LocalDate
    ): Valued {
        val dates = runs.flatMap { (_, charts) -> charts.flatMap { it.dates } }.toSortedSet()
        // Growth goes on from the day before a run with what that measures.
        val turns = runs.drop(1).flatMap { (from) -> listOf(from.minusDays(1), from) } - dates
        val historyAssetIds = ConcurrentHashMap.newKeySet<String>()
        // Kept once the last days are known: a chart valued a second time has those of the first as well.
        val replayed = ConcurrentHashMap<Chart, List<CachedSnapshot>>()
        val value = { between: Collection<LocalDate> ->
            val perPortfolio =
                concurrently(
                    runs
                        .first()
                        .second.indices
                        .toList()
                ) { portfolio ->
                    runs.map { (_, charts) ->
                        snapshots(charts[portfolio], dates, between, historyAssetIds, replayed)
                    }
                }
            runs.indices.map { run -> perPortfolio.map { it[run] } }
        }
        val onDates = value(turns)
        val between = turns + onDates.flatMap(DaysBetween::toLookInto).toSet().minus(turns.toSet())
        val valued = if (between.size == turns.size) onDates else value(between)
        concurrently(replayed.entries.toList()) { (chart, snapshots) ->
            snapshotCache.store(chart.own.portfolio, snapshots, chart.key)
        }
        inputs.ensureAssetHistory(historyAssetIds, startDate)
        val starts =
            valued.flatMapIndexed { index, series ->
                val until = runs.getOrNull(index + 1)?.first ?: LocalDate.MAX
                DaysBetween.startsOf(series).filter { it >= runs[index].first && it < until }
            }
        return Valued(
            runs.map { it.second },
            runs.zip(valued) { (from), series -> from to series },
            dates + starts
        )
    }

    /** [chart] valued on each of [dates], and of the days [between] them that are kept but not shown. */
    private fun snapshots(
        chart: Chart,
        dates: Set<LocalDate>,
        between: Collection<LocalDate>,
        historyAssetIds: MutableSet<String>,
        replayed: MutableMap<Chart, List<CachedSnapshot>>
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
                val portfolio = chart.own.portfolio
                val transactions = transactionsOf(chart.own)
                // The dates other charts asked for today stay, or each would throw out the other's.
                val all = (asked + cached.keys).sorted()
                log.debug("Cache MISS: portfolio={}, dates={}", portfolio.code, all.size)
                val read = { days: List<LocalDate> -> inputs.prices(portfolio, transactions, days, historyAssetIds) }
                val prices = chart.own.prices.computeIfAbsent(all, read)
                val snapshots =
                    replayer.replay(portfolio, transactions, all, prices, chart.omitted).map {
                        it.copy(
                            charted = it.valuationDate in dates || cached[it.valuationDate]?.charted == true,
                            assets = if (it.valuationDate == all.last()) chart.own.assets else emptyList()
                        )
                    }
                replayed[chart] = snapshots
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

    /**
     * [work] on each of [items], [AGGREGATE_CONCURRENCY] at a time, as the caller. One at a
     * time, a cold 18-portfolio wealth page ran over 100s on kauri and hit the 60s
     * bulk-price read timeout.
     */
    private fun <T, R> concurrently(
        items: List<T>,
        work: (T) -> R
    ): List<R> {
        val caller = SecurityContextHolder.getContext()
        val permits = Semaphore(AGGREGATE_CONCURRENCY)
        return runBlockingTraced(Dispatchers.IO) {
            items
                .map { item ->
                    async {
                        permits.withPermit {
                            caller.runAs { work(item) }
                        }
                    }
                }.awaitAll()
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ChartValuer::class.java)

        // Portfolios valued at once. Each cold calculation makes bulk
        // price and FX calls to bc-data, whose 512m heap is the constraint.
        const val AGGREGATE_CONCURRENCY = 4
    }
}

/** One portfolio of a chart, with the holdings that growth or income leaves out for what its trns do not say. */
class ChartedPortfolio(
    val portfolio: Portfolio,
    val assets: List<ChartedAsset>,
    val incomeApart: List<LeftOut>,
    val cached: List<CachedSnapshot>,
    var readTransactions: List<Trn>? = null
) {
    /** The prices and rates read for it so far, by the days they were asked for: its charts can need the same ones. */
    val prices = ConcurrentHashMap<List<LocalDate>, HistoricalPrices>()

    val assetIds: Set<String> = assets.filterNot { it.isCash || it.isOutside }.map { it.id }.toSet()

    fun omittedOn(day: LocalDate) = Omitted(listOf(assets).leftOutBetween(day, day).single().leftOut, incomeApart)

    /** Those of [apart] that are in this. An account in cash is not among the assets: any can have it. */
    fun heldOf(
        apart: List<LeftOut>,
        all: List<ChartedPortfolio>
    ) = apart.filter { asset -> asset.assetId in assetIds || all.none { asset.assetId in it.assetIds } }
}

/** One portfolio's part in a chart: when to value it, and what is at hand to do so. */
class Chart(
    val own: ChartedPortfolio,
    val dates: List<LocalDate>,
    val cached: List<CachedSnapshot>,
    val omitted: Omitted,
    /** What tells its series apart from the portfolio's own in the cache; null when it is that one. */
    val key: Omitted?
)

/** The [charts] of each run with the days they count from, each valued on the same days, and those to show. */
class Valued(
    val charts: List<List<Chart>>,
    val runs: List<Pair<LocalDate, List<List<CachedSnapshot>>>>,
    val shown: Set<LocalDate>
) {
    val dates: List<LocalDate> =
        runs
            .first()
            .second
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .map { it.valuationDate }

    /**
     * For each portfolio the trades that it paid or was paid for in another of these. None where that makes no
     * difference: it does where one of them does not know what moved, or paid with money that it never got, or where
     * all the money they have came from each other. What one paid is then not money that came in for the other.
     */
    fun movedInside(): List<Set<String>> {
        val portfolios = runs.first().second.indices
        val isPlain = { series: List<List<CachedSnapshot>> ->
            val days = series.flatten()
            days.all { it.netContributions != null && !it.isUnpaid } && !days.liveOffEachOther()
        }
        if (runs.all { (_, series) -> isPlain(series) }) return portfolios.map { emptySet() }
        val moved =
            portfolios.map { portfolio ->
                runs.flatMap { (_, series) -> series[portfolio].lastOrNull()?.transfers.orEmpty() }.toSet()
            }
        val timesMoved = moved.flatten().groupingBy { it }.eachCount()
        return moved.map { own -> own.filter { timesMoved.getValue(it) > 1 }.toSet() }
    }

    /** Whether on some day money came into these portfolios, but into none of them from outside. */
    private fun List<CachedSnapshot>.liveOffEachOther(): Boolean =
        groupBy { it.valuationDate }
            .values
            .any { day -> day.any { it.isPaidInto } && day.none { it.isPaidFromOutside } }
}