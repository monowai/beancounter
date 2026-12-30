package com.beancounter.marketdata.price.history

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.PriceHistoryResponse
import com.beancounter.common.contracts.PricePoint
import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.model.Asset
import com.beancounter.common.model.MarketData
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.price.MarketDataRepo
import com.beancounter.marketdata.providers.MarketDataPriceProvider
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate

/**
 * Stored price history read for charts and valuations, rebased onto the latest share basis.
 * DB only for the bulk read; the single-asset history also consults the provider's splits.
 */
@Service
class PriceHistoryReader(
    private val marketDataRepo: MarketDataRepo,
    private val assetFinder: AssetFinder,
    private val priceSplits: PriceSplits,
    priceProviders: List<MarketDataPriceProvider> = emptyList()
) {
    private val log = LoggerFactory.getLogger(PriceHistoryReader::class.java)

    /**
     * Provider IDs that persist already-adjusted close prices, handed to [SplitAdjuster]
     * to suppress double-adjustment.
     */
    private val adjustedSources: Set<String> =
        priceProviders
            .filter { it.shipsAdjustedClose() }
            .map { it.getId() }
            .toSet()

    init {
        if (adjustedSources.isNotEmpty()) {
            log.info("SplitAdjuster will skip already-adjusted sources: {}", adjustedSources)
        }
    }

    /**
     * Get market data for multiple assets across multiple dates (DB-only, no provider calls).
     * For dates without exact matches (weekends/holidays), falls back to the nearest prior price.
     * Returns closes on the latest share basis, keyed by date string, with the factors that
     * take a quantity held on each date to that basis. [knownSplits], by asset id, are splits
     * the caller has trns for; stored rows that never recorded one are rebased by them.
     *
     * Implementation note: a single window query loads every row for the requested assets
     * between [min(dates) - FALLBACK_LOOKBACK_DAYS] and [max(dates)]; assets without one by
     * the first date add the last row they had before, in one more query. Exact + nearest-prior
     * resolution then runs in memory. The prior implementation issued a per-(asset, date)
     * `findTop1...` fallback query for every weekend/holiday slot, which timed out under
     * the wealth-performance "ALL" chart load (assets × ~50 monthly dates → hundreds of DB
     * roundtrips, > 30s read-timeout on bc-position → /api/prices/bulk).
     */
    @Transactional
    fun getBulkMarketData(
        assets: Collection<Asset>,
        dates: Collection<LocalDate>,
        knownSplits: Map<String, List<SplitEvent>> = emptyMap()
    ): BulkPriceResponse {
        if (assets.isEmpty() || dates.isEmpty()) return BulkPriceResponse()

        val started = System.nanoTime()
        val minDate = dates.min()
        val maxDate = dates.max()
        val window =
            marketDataRepo.findByAssetInAndPriceDateBetween(
                assets,
                minDate.minusDays(FALLBACK_LOOKBACK_DAYS),
                maxDate
            )
        // Per-asset chronological list — already ascending from the query's ORDER BY.
        // Rebase onto the latest post-split basis before resolution so wealth / TWR
        // charts don't span split dates with raw pre-split closes (the DB stores raw
        // closes for any provider that doesn't carry split coefficients on each row,
        // e.g. Alpha TIME_SERIES_DAILY).
        val stored = (rowsBefore(window, assets, minDate) + window).groupBy { it.asset.id }
        val splits =
            stored
                .mapValues { (id, series) ->
                    SplitAdjuster.splitEvents(series.map(PricePoint::from), knownSplits[id].orEmpty())
                }.filterValues { it.isNotEmpty() }
        val byAsset =
            stored.mapValues { (id, series) -> adjustSeriesForSplits(series, splits[id]) }

        val result = mutableMapOf<String, List<MarketData>>()
        for (date in dates) {
            val mdList = mutableListOf<MarketData>()
            for (asset in assets) {
                val series = byAsset[asset.id] ?: continue
                val resolved = nearestOnOrBefore(series, date)
                if (resolved != null) mdList.add(resolved)
            }
            result[date.toString()] = mdList
        }
        logBulkTiming(assets.size, dates.size, window.size, started)
        return BulkPriceResponse(result, splitFactors(splits, dates))
    }

    /**
     * [prices] per share as it is after [knownSplits], by asset id. A split after the last stored close, or
     * after the date that was asked for, leaves that close per share of before it.
     */
    fun afterSplits(
        prices: Collection<MarketData>,
        knownSplits: Map<String, List<SplitEvent>>
    ): Collection<MarketData> =
        if (knownSplits.isEmpty()) {
            prices
        } else {
            prices.map { price ->
                val splits =
                    SplitAdjuster.splitEvents(
                        listOf(PricePoint.from(price)),
                        knownSplits[price.asset.id].orEmpty()
                    )
                adjustSeriesForSplits(listOf(price), splits).single()
            }
        }

    /** By date, then asset id, what one share held that day has since become; one is left out. */
    private fun splitFactors(
        splits: Map<String, Map<LocalDate, BigDecimal>>,
        dates: Collection<LocalDate>
    ): Map<String, Map<String, BigDecimal>> =
        dates
            .associate { date ->
                date.toString() to
                    splits
                        .mapValues { (_, events) -> SplitAdjuster.factorAfter(events, date) }
                        .filterValues { it.compareTo(BigDecimal.ONE) != 0 }
            }.filterValues { it.isNotEmpty() }

    // Split adjustment can call the event provider per asset, so a cold bulk read is slow
    // with nothing else logged. WARN when slow so the next stall shows in the pod log.
    private fun logBulkTiming(
        assets: Int,
        dates: Int,
        rows: Int,
        started: Long
    ) {
        val elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis()
        if (elapsedMs >= SLOW_BULK_MS) {
            log.warn("Slow bulk prices: {}ms for {} assets x {} dates ({} rows)", elapsedMs, assets, dates, rows)
        } else {
            log.debug("Bulk prices: {}ms for {} assets x {} dates ({} rows)", elapsedMs, assets, dates, rows)
        }
    }

    /**
     * The last row before the window of each asset that has none in it by [minDate]: a share that has not
     * traded for long, or a PRIVATE asset, whose owner can go months between updates (#1045). A close stands
     * until there is a later one, however old, as it does where holdings are valued for a single day.
     */
    private fun rowsBefore(
        window: List<MarketData>,
        assets: Collection<Asset>,
        minDate: LocalDate
    ): List<MarketData> {
        val covered = window.filterNot { it.priceDate.isAfter(minDate) }.map { it.asset.id }.toSet()
        val missing = assets.filterNot { it.id in covered }
        val (private, listed) = missing.partition { it.market.code == PrivateMarketDataProvider.ID }
        val ofPrivate =
            private.mapNotNull {
                marketDataRepo.findTop1ByAssetAndPriceDateLessThanEqualOrderByPriceDateDesc(it, minDate).orElse(null)
            }
        if (listed.isEmpty()) return ofPrivate
        return ofPrivate + marketDataRepo.findLatestByAssetInAndPriceDateLessThanEqual(listed, minDate)
    }

    /**
     * Apply [SplitAdjuster] to a chronological [MarketData] series and write the
     * adjusted OHLC back into the returned rows, so the bulk read path that feeds
     * `svc-position` performance charts sees a rebased basis.
     *
     * [splits] come from the `split` column on the stored rows and from the caller, never from
     * the event provider: the bulk read is DB-only. Asking the provider per asset made a
     * cold wealth page fire two EODHD calls per asset inside this transaction and
     * stall past svc-position's 60s read timeout (kauri, 2026-10-03). A split the
     * database never stamped, and the caller does not know of, stays unadjusted here until
     * `repairSplits` stamps it.
     */
    private fun adjustSeriesForSplits(
        series: List<MarketData>,
        splits: Map<LocalDate, BigDecimal>?
    ): List<MarketData> {
        if (splits == null) return series
        val adjusted = SplitAdjuster.adjust(series.map(PricePoint::from), splits, adjustedSources)
        return series.zip(adjusted).map { (md, point) ->
            val unchanged =
                listOf(
                    point.close to md.close,
                    point.open to md.open,
                    point.high to md.high,
                    point.low to md.low
                ).all { (rebased, stored) -> rebased.compareTo(stored) == 0 }
            if (unchanged) {
                md
            } else {
                MarketData(
                    asset = md.asset,
                    priceDate = md.priceDate,
                    open = point.open,
                    close = point.close,
                    source = md.source
                ).also {
                    it.high = point.high
                    it.low = point.low
                    it.previousClose = point.previousClose
                    it.change = point.change
                    it.changePercent = point.changePercent
                    it.volume = md.volume
                    it.split = point.split
                    it.dividend = md.dividend
                }
            }
        }
    }

    /**
     * The latest entry with `priceDate <= target` in an ascending-sorted series. A chart asks for
     * hundreds of dates over years of rows, so each is searched for rather than scanned to.
     */
    private fun nearestOnOrBefore(
        seriesAsc: List<MarketData>,
        target: LocalDate
    ): MarketData? {
        val firstAfter = seriesAsc.binarySearch { if (it.priceDate.isAfter(target)) 1 else -1 }.inv()
        return seriesAsc.getOrNull(firstAfter - 1)
    }

    /**
     * Get the price history for an asset between two dates.
     * Returns the hydrated asset plus a chronological list of prices
     * (no repeated asset per row).
     */
    @Transactional
    fun getPriceHistory(
        assetId: String,
        from: LocalDate,
        to: LocalDate
    ): PriceHistoryResponse {
        val asset = assetFinder.find(assetId)
        val rawPrices =
            marketDataRepo
                .findPriceHistory(assetId, from, to)
                .map(PricePoint::from)
        val splitEvents = priceSplits.collectSplitEvents(asset, from, to)
        return PriceHistoryResponse(
            asset = asset,
            prices = SplitAdjuster.adjust(rawPrices, splitEvents, adjustedSources)
        )
    }

    companion object {
        // How far before the earliest requested date to extend the bulk window
        // load. Covers long weekends + bank-holiday clusters so the in-memory
        // nearest-prior fallback has something to resolve to. 10 days is plenty
        // for any developed market.
        internal const val FALLBACK_LOOKBACK_DAYS = 10L
        private const val SLOW_BULK_MS = 5_000L
    }
}