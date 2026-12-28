package com.beancounter.common.model

import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.plusKnown
import java.math.BigDecimal

/**
 * External cash flows across a portfolio's boundary on one day: [inflow] the money in
 * (zero or more), [outflow] the money out, signed negative (zero or less). Null when what moved is
 * not known.
 */
data class DayFlows(
    val inflow: BigDecimal? = BigDecimal.ZERO,
    val outflow: BigDecimal? = BigDecimal.ZERO
) {
    operator fun plus(other: DayFlows): DayFlows =
        DayFlows(
            inflow plusKnown other.inflow,
            outflow plusKnown other.outflow
        )

    /** Both amounts at [rate]; null when there is none. */
    fun convertedAt(rate: BigDecimal?): DayFlows = DayFlows(inflow convertedAt rate, outflow convertedAt rate)

    fun isZero(): Boolean = inflow?.signum() == 0 && outflow?.signum() == 0

    companion object {
        val NONE = DayFlows()
    }
}