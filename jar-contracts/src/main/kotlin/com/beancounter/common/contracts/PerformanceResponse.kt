package com.beancounter.common.contracts

import com.beancounter.common.model.Currency
import com.beancounter.common.utils.Money
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal
import java.time.LocalDate

data class PerformanceDataPoint(
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val date: LocalDate,
    /**
     * Null from the first day growth cannot be measured: the portfolio is worth less than nothing,
     * or holds units that add up to nothing. When that is how it begins, only until money comes in to
     * start from. So is [cumulativeReturn].
     */
    @get:Money
    val growthOf1000: BigDecimal? = null,
    @get:Money
    val marketValue: BigDecimal = BigDecimal.ZERO,
    @get:Money
    val netContributions: BigDecimal = BigDecimal.ZERO,
    val cumulativeReturn: BigDecimal? = null,
    @get:Money
    val cumulativeDividends: BigDecimal = BigDecimal.ZERO,
    /**
     * On a day with an external flow, what was held at the start of the day (after a split) at the
     * day's prices. Kept from clients; it lets portfolios be combined. Null when there was no flow.
     */
    @JsonIgnore
    val valueBeforeFlow: BigDecimal? = null,
    /** Whether anything was held, cash included, whatever it added up to. Kept from clients like [valueBeforeFlow]. */
    @JsonIgnore
    val holdsUnits: Boolean = false
)

data class PerformanceData(
    val currency: Currency,
    val series: List<PerformanceDataPoint> = emptyList(),
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val firstTradeDate: LocalDate? = null
)

data class PerformanceResponse(
    override val data: PerformanceData
) : Payload<PerformanceData>