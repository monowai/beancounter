package com.beancounter.common.contracts

import com.beancounter.common.model.Currency
import com.beancounter.common.model.LeftOut
import com.beancounter.common.utils.Money
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

data class PerformanceDataPoint(
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val date: LocalDate,
    /**
     * Null on a day [marketValue] is, and from the first day growth cannot be measured: the portfolio is
     * worth less than nothing, holds units that add up to nothing, or was paid an amount that is not
     * known. When that is how it begins, or begins again once everything was taken out, only until money
     * comes in to start from. So is [cumulativeReturn].
     */
    @get:Money
    val growthOf1000: BigDecimal? = null,
    /** Null when the price or rate of something held that day is not known. */
    @get:Money
    val marketValue: BigDecimal? = BigDecimal.ZERO,
    /**
     * Null from the first day money moved at a rate that is not known. Null too, as [cumulativeDividends]
     * and [cumulativeIncome] are, on a day when all that was ever held by then is left out.
     */
    @get:Money
    val netContributions: BigDecimal? = BigDecimal.ZERO,
    val cumulativeReturn: BigDecimal? = null,
    /** That of the holdings [PerformanceData.incomeLeftOut] does not name. Null when it names all there are. */
    @get:Money
    val cumulativeDividends: BigDecimal? = BigDecimal.ZERO,
    /** [cumulativeDividends] and other income, such as rent, and interest on cash. */
    @get:Money
    val cumulativeIncome: BigDecimal? = BigDecimal.ZERO
)

data class PerformanceData(
    val currency: Currency,
    val series: List<PerformanceDataPoint> = emptyList(),
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val firstTradeDate: LocalDate? = null,
    /**
     * Holdings that growth and contributions leave out from the day what they cost is not known, until they are
     * sold out. Days before that keep them. Their value is in [PerformanceDataPoint.marketValue]. When they were
     * all there was on a day, those their owner keeps out of performance are named too, as
     * [LeftOut.Reason.NOT_MEASURED].
     */
    val leftOut: List<LeftOut> = emptyList(),
    /**
     * Holdings and accounts that the dividend and income lines leave out from the day they earned something at a
     * rate that is not known. Growth counts them, unless [leftOut] names them too.
     */
    val incomeLeftOut: List<LeftOut> = emptyList()
)

data class PerformanceResponse(
    override val data: PerformanceData
) : Payload<PerformanceData>