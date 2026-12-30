package com.beancounter.common.contracts

import com.beancounter.common.model.Currency
import com.beancounter.common.model.LeftOut
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

/**
 * One row of an aggregated, period-relative performance series for a set of
 * portfolios converted to a single display currency.
 *
 * Period-relative fields (`netContributions`, `cumulativeDividends`,
 * `cumulativeIncome`, `investmentGain`) are baselined from the first point in the requested window
 * — series[0] returns zero for these. `lifetimeContributions` carries the
 * inception-to-date total at this date for tooltip / context use.
 *
 * Composite TWR (`growthOf1000`, `cumulativeReturn`) is chained sub-period
 * with beginning-of-sub-period AUM weights in display currency, per GIPS. Both are null
 * from the first day the portfolios together are worth less than nothing, and on a day
 * [marketValue] is: when the price or rate of something held is not known. The contributions and
 * gain are null from the first day money moved at a rate that is not known.
 */
data class AggregatedPerformanceDataPoint(
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val date: LocalDate,
    val growthOf1000: BigDecimal? = null,
    val cumulativeReturn: BigDecimal? = null,
    val marketValue: BigDecimal? = BigDecimal.ZERO,
    val netContributions: BigDecimal? = BigDecimal.ZERO,
    val lifetimeContributions: BigDecimal? = BigDecimal.ZERO,
    val cumulativeDividends: BigDecimal? = BigDecimal.ZERO,
    /** [cumulativeDividends] and other income, such as rent, and interest on cash. */
    val cumulativeIncome: BigDecimal? = BigDecimal.ZERO,
    /** Gain since the first day whose value is known. Null on a day whose value is not. */
    val investmentGain: BigDecimal? = BigDecimal.ZERO
)

data class AggregatedPerformanceData(
    val currency: Currency,
    val series: List<AggregatedPerformanceDataPoint> = emptyList(),
    /**
     * Aggregate money-weighted return (XIRR) for the requested window, as an
     * annualised decimal (0.10 = +10% p.a.). Null when the flows have no
     * return. For windows under a year it is the window's own return, not
     * annualised (GIPS); label it "cumulative", not "p.a."
     */
    val xirr: BigDecimal? = null,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val firstTradeDate: LocalDate? = null,
    /** See [PerformanceData.leftOut]; named once however many portfolios hold it. */
    val leftOut: List<LeftOut> = emptyList(),
    /** See [PerformanceData.incomeLeftOut]: a holding is left out of the lines of all portfolios that have it. */
    val incomeLeftOut: List<LeftOut> = emptyList()
)

data class AggregatedPerformanceResponse(
    override val data: AggregatedPerformanceData
) : Payload<AggregatedPerformanceData>

data class AggregatedPerformanceRequest(
    val portfolioCodes: List<String>,
    val months: Int = 12,
    val displayCurrency: String
)