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
     * Null on a day [marketValue] is, and from the first day growth cannot be measured: the portfolio is
     * worth less than nothing, holds units that add up to nothing, or was paid an amount that is not
     * known. So is [cumulativeReturn].
     */
    @get:Money
    val growthOf1000: BigDecimal? = null,
    /** Null when the price or rate of something held that day is not known. */
    @get:Money
    val marketValue: BigDecimal? = BigDecimal.ZERO,
    /** Null from the first day money moved at a rate that is not known. */
    @get:Money
    val netContributions: BigDecimal? = BigDecimal.ZERO,
    val cumulativeReturn: BigDecimal? = null,
    /** Null from the first dividend paid at a rate that is not known. */
    @get:Money
    val cumulativeDividends: BigDecimal? = BigDecimal.ZERO,
    /**
     * On a day with an external flow, what was held at the start of the day (after a split) at the
     * day's prices. Kept from clients; it lets portfolios be combined. Null when there was no flow.
     */
    @JsonIgnore
    val valueBeforeFlow: BigDecimal? = null,
    /**
     * [marketValue] as growth is measured on it: a holding without a price that day counts at its own
     * last known one. Null when it never had one. Kept from clients like [valueBeforeFlow].
     */
    @JsonIgnore
    val growthValue: BigDecimal? = marketValue,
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