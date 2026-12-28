package com.beancounter.position.irr

import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate

/**
 * A valuation snapshot at a point in time, optionally with an external cash flow.
 *
 * @param date the valuation date
 * @param marketValue total portfolio market value on this date (after any cash flow)
 * @param externalCashFlow net external cash flow since the previous snapshot (positive=deposit, negative=withdrawal)
 * @param holdsUnits whether anything is held, cash included, whatever it adds up to
 */
data class ValuationSnapshot(
    val date: LocalDate,
    val marketValue: BigDecimal,
    val externalCashFlow: BigDecimal = BigDecimal.ZERO,
    val holdsUnits: Boolean = false
) {
    /**
     * Whether growth can be measured from here. Less than nothing is no stake to grow, and nor are
     * holdings that add up to nothing: shares bought from a cash account no deposit was recorded in.
     */
    val isMeasurable: Boolean
        get() = marketValue.signum() > 0 || (marketValue.signum() == 0 && !holdsUnits)
}

/**
 * Calculates Time-Weighted Return (TWR) using the chain-linking method.
 *
 * TWR measures portfolio performance independent of external cash flows (deposits/withdrawals),
 * making it the GIPS-compliant standard for comparing fund managers.
 *
 * For each sub-period between cash flows:
 *   r_i = (V_end - CF_end) / V_start
 * where V_end is the portfolio value (after cash flow), CF_end is the cash flow,
 * and V_start is the previous portfolio value (after its cash flow).
 *
 * TWR = product of (1 + r_i) - 1
 */
@Service
class TwrCalculator {
    /**
     * Calculate the cumulative TWR from a series of valuation snapshots.
     *
     * @param snapshots ordered by date, each with market value and optional external cash flow
     * @return cumulative TWR as a decimal (0.15 = 15% return), or null when it cannot be measured
     */
    fun calculate(snapshots: List<ValuationSnapshot>): BigDecimal? {
        if (snapshots.size < 2) return BigDecimal.ZERO
        return factors(snapshots).last()?.subtract(BigDecimal.ONE)?.setScale(RESULT_SCALE, RoundingMode.HALF_UP)
    }

    /**
     * Calculate a Growth of $1,000 series from valuation snapshots.
     *
     * @param snapshots ordered by date
     * @return list of growth values, one per snapshot (starts at 1000). Null from the first
     *   snapshot growth cannot be measured at: whatever follows would have no start to compare with.
     */
    fun calculateSeries(snapshots: List<ValuationSnapshot>): List<BigDecimal?> =
        factors(snapshots).map { it?.multiply(GROWTH_BASE, MC) }

    /** The chain-linked growth factor at each snapshot, starting at 1. */
    private fun factors(snapshots: List<ValuationSnapshot>): List<BigDecimal?> {
        if (snapshots.isEmpty()) return emptyList()
        val opening = if (snapshots.first().isMeasurable) BigDecimal.ONE else null
        return snapshots.zipWithNext().runningFold(opening) { factor, (start, end) ->
            subPeriodFactor(start, end)?.let { factor?.multiply(it, MC) }
        }
    }

    private fun subPeriodFactor(
        start: ValuationSnapshot,
        end: ValuationSnapshot
    ): BigDecimal? =
        if (end.isMeasurable) {
            subPeriodFactor(start.marketValue, end.marketValue - end.externalCashFlow)
        } else {
            null
        }

    companion object {
        private const val RESULT_SCALE = 6
        private val MC = MathContext.DECIMAL128

        /** What every growth-of-1000 series starts at: the value of 1000 invested on the first date. */
        val GROWTH_BASE: BigDecimal = BigDecimal("1000")

        /**
         * Growth from [opening] to [closing], the value before that day's flow. Null when [closing]
         * is less than nothing. An opening of nothing has nothing to grow, so growth carries over:
         * money coming in is measured from the close of the day it arrives.
         */
        fun subPeriodFactor(
            opening: BigDecimal,
            closing: BigDecimal
        ): BigDecimal? =
            when {
                opening.signum() == 0 -> BigDecimal.ONE
                closing.signum() < 0 -> null
                else -> closing.divide(opening, MC)
            }
    }
}
