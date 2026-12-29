package com.beancounter.position.performance.cache

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.model.LeftOut
import com.beancounter.position.irr.ValuationSnapshot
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
    /** The holdings left out of all but [marketValue], the same on every day of a series. */
    val leftOut: List<LeftOut> = emptyList(),
    /**
     * The assets a series measures or leaves out, on its last day alone: a combined chart leaves out what any
     * of its portfolios does, and finds those that hold it by this.
     */
    val assetIds: Set<String> = emptySet(),
    /** The accounts in cash a series measures, on its last day alone. */
    val cashIds: Set<String> = emptySet(),
    /**
     * The trades up to this day that money moved for between this portfolio and another, at a rate that is not
     * known: in a chart with that other one none of it came or went.
     */
    val unratedTransfers: Set<String> = emptySet(),
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.cumulativeIncome]. */
    val cumulativeIncome: BigDecimal? = BigDecimal.ZERO,
    /** See [com.beancounter.common.contracts.PerformanceDataPoint.isUnpaid]. */
    val isUnpaid: Boolean = false,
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
            isUnpaid = isUnpaid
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

    fun findSnapshots(
        key: SeriesKey,
        dates: List<LocalDate>
    ): List<CachedSnapshot>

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