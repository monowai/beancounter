package com.beancounter.position.performance.cache

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.position.performance.LeftOutTime
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * What a portfolio's series is without: growth without the holdings of [leftOut], and the income lines without
 * those of [incomeApart], whose income is kept apart. Nor does growth see money come or go for [transfers]: trades
 * that one portfolio of a combined chart pays or is paid for in another.
 */
data class Omitted(
    val leftOut: List<LeftOutTime> = emptyList(),
    val incomeApart: List<LeftOut> = emptyList(),
    val transfers: Set<String> = emptySet()
)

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
     * They are without what [omitted] names, or without what the portfolio's own chart leaves out at its end.
     *
     * A trn or a price takes the snapshots from its date on out of the cache, and the older ones that are
     * left would show a series frozen before it. A replay always values the day it runs, so a series
     * without [endDate] is one of those, or was computed on an earlier day.
     */
    fun fresh(
        portfolio: Portfolio,
        endDate: LocalDate,
        omitted: Omitted? = null
    ): List<CachedSnapshot> {
        val cached = load(portfolio.seriesKey(omitted))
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
        snapshots: List<CachedSnapshot>,
        omitted: Omitted? = null
    ) {
        try {
            if (!cacheService.isAvailable()) return
            cacheService.storeSnapshots(portfolio.seriesKey(omitted), snapshots)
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

    private fun Portfolio.seriesKey(omitted: Omitted?) = SeriesKey(id, currency.code, omitted?.let(::keyOf).orEmpty())

    /** Of one length however many there are. */
    private fun keyOf(omitted: Omitted) =
        UUID
            .nameUUIDFromBytes(
                listOf(
                    omitted.leftOut.map { "${it.assetId}@${it.from}/${it.to}/${it.next}" },
                    omitted.incomeApart.map { it.assetId },
                    omitted.transfers
                ).joinToString(";") { it.sorted().joinToString(",") }.toByteArray()
            ).toString()

    companion object {
        private val log = LoggerFactory.getLogger(PerformanceSnapshotCache::class.java)
    }
}