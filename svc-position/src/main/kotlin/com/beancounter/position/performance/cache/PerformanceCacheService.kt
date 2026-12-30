package com.beancounter.position.performance.cache

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.position.irr.Funding
import com.beancounter.position.irr.GrowthDay
import com.beancounter.position.performance.ChartedAsset
import com.beancounter.position.performance.DaysBetween
import java.math.BigDecimal
import java.time.LocalDate

/** What a portfolio came to on one day. */
data class CachedSnapshot(
    val valuationDate: LocalDate,
    /** Null when the price or rate of something held that day is not known. */
    val marketValue: BigDecimal?,
    /** Null when it moved at a rate that is not known; [netContributions] is then null from this day on. */
    val externalCashFlow: BigDecimal?,
    val netContributions: BigDecimal?,
    val cumulativeDividends: BigDecimal?,
    /** Whether anything was held, cash included, whatever it added up to. */
    val holdsUnits: Boolean = false,
    /** On a day with an entry, what was held at the start of it (after a split) at the day's prices. */
    val valueBeforeFlow: BigDecimal? = null,
    /**
     * [measuredValue] as growth is measured on it: a holding without a price that day counts at its own last known
     * one. Null when it never had one.
     */
    val growthValue: BigDecimal? = marketValue,
    /** Whether a holding was below nothing on this day or since the snapshot before it. */
    val owes: Boolean = false,
    /** False for a day between a chart's dates, valued for its growth alone; see [DaysBetween]. */
    val charted: Boolean = true,
    /** [marketValue] without what growth leaves out. */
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
    /** Whether units are held, or were when the day began, that no money ever came in from outside for. */
    val isUnpaid: Boolean = false,
    /**
     * Whether money came in from outside since the portfolio last held nothing after holding something, be it spent
     * by now.
     */
    val isPaidInto: Boolean = false,
    /** Whether any of the money of [isPaidInto] came from anywhere but another portfolio. */
    val isPaidFromOutside: Boolean = false,
    /** The assets held that growth leaves out. */
    val leftOutHeld: Set<String> = emptySet(),
    /** What holdings with an entry of no known rate earned so far; the sums above are without it. */
    val incomeApart: List<IncomeApart> = emptyList()
) {
    /** What growth is worked out from. */
    internal fun toGrowthDay() =
        GrowthDay(
            value = measuredValue,
            flow = externalCashFlow,
            valueBeforeFlow = valueBeforeFlow,
            holdsUnits = holdsUnits,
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