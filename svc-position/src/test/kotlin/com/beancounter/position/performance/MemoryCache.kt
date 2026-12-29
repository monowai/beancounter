package com.beancounter.position.performance

import com.beancounter.position.performance.cache.CachedSnapshot
import com.beancounter.position.performance.cache.PerformanceCacheService
import com.beancounter.position.performance.cache.SeriesKey
import java.time.LocalDate

/** Keeps each series as it was last stored, so that a test can chart it a second time. */
internal class MemoryCache : PerformanceCacheService {
    private val series = mutableMapOf<SeriesKey, List<CachedSnapshot>>()

    override fun findAllSnapshots(key: SeriesKey) = series[key].orEmpty()

    override fun findSnapshots(
        key: SeriesKey,
        dates: List<LocalDate>
    ) = findAllSnapshots(key).filter { it.valuationDate in dates }

    override fun storeSnapshots(
        key: SeriesKey,
        snapshots: List<CachedSnapshot>
    ) {
        series[key] = snapshots
    }

    override fun invalidateFrom(
        portfolioId: String,
        fromDate: LocalDate
    ) = Unit

    override fun invalidateOnDate(date: LocalDate) = Unit

    override fun invalidateFromDate(fromDate: LocalDate) = Unit

    override fun invalidatePortfolio(portfolioId: String) = Unit

    override fun isAvailable() = true
}