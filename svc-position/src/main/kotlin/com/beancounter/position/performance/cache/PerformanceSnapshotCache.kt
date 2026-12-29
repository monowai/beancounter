package com.beancounter.position.performance.cache

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.merged
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * What a portfolio's series is without: growth without the holdings of [leftOut], and the income lines without
 * those of [incomeApart], whose income is kept apart.
 */
data class Omitted(
    val leftOut: List<LeftOut> = emptyList(),
    val incomeApart: List<LeftOut> = emptyList()
) {
    val isNothing get() = leftOut.isEmpty() && incomeApart.isEmpty()

    operator fun plus(other: Omitted) =
        Omitted((leftOut + other.leftOut).merged(), (incomeApart + other.incomeApart).merged())

    /** What this has beside what [own] has too. */
    operator fun minus(own: Omitted) = Omitted(leftOut.beside(own.leftOut), incomeApart.beside(own.incomeApart))

    private fun List<LeftOut>.beside(own: List<LeftOut>) = filter { asset -> own.none { it.assetId == asset.assetId } }
}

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
        endDate: LocalDate,
        also: Omitted = Omitted()
    ): List<CachedSnapshot> {
        val cached = load(portfolio.seriesKey(also))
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
        also: Omitted = Omitted()
    ) {
        try {
            if (!cacheService.isAvailable()) return
            cacheService.storeSnapshots(portfolio.seriesKey(also), snapshots)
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

    private fun Portfolio.seriesKey(also: Omitted) =
        SeriesKey(id, currency.code, if (also.isNothing) "" else keyOf(also))

    /** Of one length however many there are. */
    private fun keyOf(also: Omitted) =
        UUID
            .nameUUIDFromBytes("${idsOf(also.leftOut)};${idsOf(also.incomeApart)}".toByteArray())
            .toString()

    private fun idsOf(assets: List<LeftOut>) = assets.map { it.assetId }.sorted().joinToString(",")

    companion object {
        private val log = LoggerFactory.getLogger(PerformanceSnapshotCache::class.java)
    }
}