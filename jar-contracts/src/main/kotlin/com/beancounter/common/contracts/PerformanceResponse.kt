package com.beancounter.common.contracts

import com.beancounter.common.model.Currency
import com.beancounter.common.utils.Money
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

data class PerformanceDataPoint(
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val date: LocalDate,
    @get:Money
    val growthOf1000: BigDecimal = BigDecimal.ZERO,
    @get:Money
    val marketValue: BigDecimal = BigDecimal.ZERO,
    @get:Money
    val netContributions: BigDecimal = BigDecimal.ZERO,
    val cumulativeReturn: BigDecimal = BigDecimal.ZERO,
    @get:Money
    val cumulativeDividends: BigDecimal = BigDecimal.ZERO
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