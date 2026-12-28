package com.beancounter.position.performance.cache

import com.beancounter.common.model.Portfolio
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * A portfolio's performance snapshots as last computed. A cache failure never fails a performance request.
 */
@Component
class PerformanceSnapshotCache(
    private val cacheService: PerformanceCacheService
) {
    /**
     * [portfolio]'s snapshots in its currency, oldest first, while they still reach [endDate]; none otherwise.
     *
     * A trn or a price takes the snapshots from its date on out of the cache, and the older ones that are
     * left would show a series frozen before it. A replay always values the day it runs, so a series
     * without [endDate] is one of those, or was computed on an earlier day.
     */
    fun fresh(
        portfolio: Portfolio,
        endDate: LocalDate
    ): List<CachedSnapshot> {
        val cached = load(portfolio.seriesKey())
        val isFresh = cached.any { it.valuationDate == endDate }
        log.debug(
            "Cache {}: portfolio={}, snapshots={}",
            if (isFresh) "FRESH" else "STALE",
            portfolio.code,
            cached.size
        )
        return if (isFresh) cached.sortedBy { it.valuationDate } else emptyList()
    }

    fun store(
        portfolio: Portfolio,
        snapshots: List<CachedSnapshot>
    ) {
        try {
            if (!cacheService.isAvailable()) return
            cacheService.storeSnapshots(portfolio.seriesKey(), snapshots)
        } catch (e: DataAccessException) {
            log.warn("Cache store failed, computation unaffected: {}", e.message)
        }
    }

    private fun load(key: SeriesKey): List<CachedSnapshot> {
        if (!cacheService.isAvailable()) return emptyList()
        return try {
            cacheService.findAllSnapshots(key)
        } catch (e: DataAccessException) {
            log.warn("Cache lookup failed, proceeding without cache: {}", e.message)
            emptyList()
        }
    }

    private fun Portfolio.seriesKey() = SeriesKey(id, currency.code)

    companion object {
        private val log = LoggerFactory.getLogger(PerformanceSnapshotCache::class.java)
    }
}