package com.beancounter.position.performance.cache

import com.beancounter.position.irr.ValuationSnapshot
import java.math.BigDecimal
import java.time.LocalDate

data class CachedSnapshot(
    val valuationDate: LocalDate,
    /** Null when the price or rate of something held that day is not known. */
    val marketValue: BigDecimal?,
    /** Null when it moved at a rate that is not known; [netContributions] is then null from this day on. */
    val externalCashFlow: BigDecimal?,
    val netContributions: BigDecimal?,
    val cumulativeDividends: BigDecimal?,
    val holdsUnits: Boolean = false,
    val valueBeforeFlow: BigDecimal? = null,
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.growthValue]. */
    val growthValue: BigDecimal? = marketValue
) {
    /** What growth is worked out from. */
    fun toValuation() =
        ValuationSnapshot(valuationDate, marketValue, externalCashFlow, holdsUnits, valueBeforeFlow, growthValue)
}

interface PerformanceCacheService {
    fun findAllSnapshots(portfolioId: String): List<CachedSnapshot>

    fun findSnapshots(
        portfolioId: String,
        dates: List<LocalDate>
    ): List<CachedSnapshot>

    fun storeSnapshots(
        portfolioId: String,
        snapshots: List<CachedSnapshot>
    )

    fun invalidateFrom(
        portfolioId: String,
        fromDate: LocalDate
    )

    fun invalidateOnDate(date: LocalDate)

    fun invalidateFromDate(fromDate: LocalDate)

    fun invalidatePortfolio(portfolioId: String)

    fun isAvailable(): Boolean
}