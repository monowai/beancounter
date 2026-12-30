package com.beancounter.position.performance.cache

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.position.irr.Funding
import com.beancounter.position.irr.ValuationSnapshot
import com.beancounter.position.performance.ChartedAsset
import com.beancounter.position.performance.DaysBetween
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
    val growthValue: BigDecimal? = marketValue,
    /** Whether a holding was below nothing on this day or since the snapshot before it. */
    val owes: Boolean = false,
    /** False for a day between a chart's dates, valued for its growth alone; see [DaysBetween]. */
    val charted: Boolean = true,
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.measuredValue]. */
    val measuredValue: BigDecimal? = marketValue,
    /**
     * The assets of the portfolio, on the last day of a series alone: they tell what a chart leaves out from
     * which day on, and a combined one which of its portfolios hold that.
     */
    val assets: List<ChartedAsset> = emptyList(),
    /**
     * The trades that money moved for between this portfolio and another, on the last day of a series alone: in a
     * chart with that other one none of it came or went.
     */
    val transfers: Set<String> = emptySet(),
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.cumulativeIncome]. */
    val cumulativeIncome: BigDecimal? = BigDecimal.ZERO,
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.isUnpaid]. */
    val isUnpaid: Boolean = false,
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.isPaidInto]. */
    val isPaidInto: Boolean = false,
    /** Whether any of the money of [isPaidInto] came from anywhere but another portfolio. */
    val isPaidFromOutside: Boolean = false,
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.leftOutHeld]. */
    val leftOutHeld: Set<String> = emptySet(),
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.incomeApart]. */
    val incomeApart: List<IncomeApart> = emptyList()
) {
    /** What growth is worked out from. */
    fun toValuation() =
        ValuationSnapshot(
            date = valuationDate,
            marketValue = measuredValue,
            externalCashFlow = externalCashFlow,
            holdsUnits = holdsUnits,
            valueBeforeFlow = valueBeforeFlow,
            growthValue = growthValue,
            funding = Funding(isUnpaid, isPaidInto)
        )
}

/**
 * A portfolio's snapshots in one currency: a combined chart takes them in its own. [alsoLeftOut] tells a
 * series apart that leaves out assets, or keeps their income apart, for another portfolio's sake; empty for the
 * portfolio's own.
 */
data class SeriesKey(
    val portfolioId: String,
    val currency: String,
    val alsoLeftOut: String = ""
)

interface PerformanceCacheService {
    fun findAllSnapshots(key: SeriesKey): List<CachedSnapshot>

    fun storeSnapshots(
        key: SeriesKey,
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