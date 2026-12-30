package com.beancounter.position.accumulation

import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.utils.DateUtils
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

internal typealias DayPair = Pair<LocalDate, IsoCurrencyPair>

/**
 * The rates of days gone by, kept between requests: they hardly ever change, and each view in another currency
 * than its portfolios needs those of every day they traded. A day whose rates are stored again is forgotten (see
 * [forget]). Another instance can take that message, so nothing is kept for longer than [KEPT_FOR].
 */
@Component
class PastRates(
    private val dateUtils: DateUtils = DateUtils()
) {
    private val rates: Cache<DayPair, BigDecimal> =
        Caffeine
            .newBuilder()
            .expireAfterWrite(KEPT_FOR)
            .maximumSize(MAX_ENTRIES)
            .build()
    private val changes = AtomicLong()

    /** The rates of [needed] that are kept, and those [read] finds of the rest. */
    internal fun of(
        needed: Set<DayPair>,
        read: (Set<DayPair>) -> Map<DayPair, BigDecimal>
    ): Map<DayPair, BigDecimal> {
        val kept = rates.getAllPresent(needed)
        val missing = needed - kept.keys
        if (missing.isEmpty()) return kept
        val changesBefore = changes.get()
        val found = read(missing)
        keep(found, changesBefore)
        return kept + found
    }

    /** What was read while a day changed can be of before that. */
    @Synchronized
    private fun keep(
        found: Map<DayPair, BigDecimal>,
        changesBefore: Long
    ) {
        if (changes.get() == changesBefore) rates.putAll(found.filterKeys { (day) -> day < dateUtils.date })
    }

    /** Forgets the rates of [date], and of the days after it that its rate can stand for. */
    @Synchronized
    fun forget(date: LocalDate) {
        changes.incrementAndGet()
        rates.asMap().keys.removeIf { (day) -> day in date..date.plusDays(DateUtils.MAX_CARRIED_DAYS) }
    }

    private companion object {
        val KEPT_FOR: Duration = Duration.ofHours(1)
        const val MAX_ENTRIES = 50_000L
    }
}