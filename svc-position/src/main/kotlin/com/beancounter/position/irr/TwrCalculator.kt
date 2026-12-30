package com.beancounter.position.irr

import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.MathContext

/**
 * Calculates Time-Weighted Return (TWR) using the chain-linking method.
 *
 * TWR measures portfolio performance independent of external cash flows (deposits/withdrawals),
 * making it the GIPS-compliant standard for comparing fund managers.
 *
 * A day with a cash flow is two steps, and any other day only the first:
 *   1. what was held, from the previous value to its value at this day's prices, before the flow;
 *   2. the rest of the day. Money in is there from the start: V_end / (V_before + CF).
 *      Money out leaves at the end: (V_end + |CF|) / V_before.
 * So the cost of a purchase is charged to all the money in it, not only to what was already held.
 *
 * TWR = product of the steps - 1
 */
@Service
class TwrCalculator {
    /**
     * The growth of 1000 on each day of [runs], ordered by date: the holdings that count need not be the same
     * throughout, see [GrowthRun]. Null on a day whose value is not known, and from the first that growth cannot
     * be measured at: whatever follows would have no start to compare with.
     */
    internal fun calculateRuns(runs: List<GrowthRun<GrowthDay>>): List<BigDecimal?> =
        runs.linked().map { it?.multiply(GROWTH_BASE, MC) }

    companion object {
        private val MC = MathContext.DECIMAL128

        /** What every growth-of-1000 series starts at: the value of 1000 invested on the first date. */
        val GROWTH_BASE: BigDecimal = BigDecimal("1000")
    }
}