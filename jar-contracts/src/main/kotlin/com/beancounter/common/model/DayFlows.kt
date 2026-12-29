package com.beancounter.common.model

import com.beancounter.common.utils.convertedAt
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
    /** Both amounts at [rate]; null when there is none. */
    fun convertedAt(rate: BigDecimal?): DayFlows = DayFlows(inflow convertedAt rate, outflow convertedAt rate)

    fun isZero(): Boolean = inflow?.signum() == 0 && outflow?.signum() == 0

    companion object {
        val NONE = DayFlows()
        private val UNKNOWN = DayFlows(null, null)

        /**
         * What [crossings] of one day come to. One nobody said the amount of is left out, and nothing is known
         * when neither another is there nor anything else is held, see [holdsOthers]. A reversal counts against
         * what it takes back: one that takes back more than the day's own entries of its kind leaves money moved
         * the other way.
         */
        fun of(
            crossings: List<Crossing>,
            holdsOthers: () -> Boolean = { false }
        ): DayFlows {
            if (crossings.isEmpty()) return NONE
            val said = crossings.filterNot { it.isUnsaid }
            if (said.any { it.money == null } || (said.isEmpty() && !holdsOthers())) return UNKNOWN
            val (paidIn, paidOut) =
                said.partition { it.isIn }.toList().map { side -> side.mapNotNull { it.money }.sumOf { it } }
            return DayFlows(
                inflow = paidIn.max(BigDecimal.ZERO) + paidOut.max(BigDecimal.ZERO),
                outflow = paidOut.min(BigDecimal.ZERO) + paidIn.min(BigDecimal.ZERO)
            )
        }
    }
}