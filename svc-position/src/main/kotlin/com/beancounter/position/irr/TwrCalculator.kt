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
 * @param externalCashFlow net external cash flow on this date (positive=deposit, negative=withdrawal)
 */
data class ValuationSnapshot(
    val date: LocalDate,
    val marketValue: BigDecimal,
    val externalCashFlow: BigDecimal = BigDecimal.ZERO
)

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
    companion object {
        private const val SCALE = 10
        private const val RESULT_SCALE = 6
        private val MC = MathContext(15, RoundingMode.HALF_UP)

        /** What every growth-of-1000 series starts at: the value of 1000 invested on the first date. */
        val GROWTH_BASE: BigDecimal = BigDecimal("1000")
    }

    /**
     * Calculate the cumulative TWR from a series of valuation snapshots.
     *
     * @param snapshots ordered by date, each with market value and optional external cash flow
     * @return cumulative TWR as a decimal (0.15 = 15% return)
     */
    fun calculate(snapshots: List<ValuationSnapshot>): BigDecimal {
        if (snapshots.size < 2) return BigDecimal.ZERO
        return factors(snapshots).last().subtract(BigDecimal.ONE).setScale(RESULT_SCALE, RoundingMode.HALF_UP)
    }

    /**
     * Calculate a Growth of $1,000 series from valuation snapshots.
     *
     * @param snapshots ordered by date
     * @return list of growth values, one per snapshot (starts at 1000)
     */
    fun calculateSeries(snapshots: List<ValuationSnapshot>): List<BigDecimal> {
        if (snapshots.isEmpty()) return emptyList()
        val grown = factors(snapshots).drop(1).map { GROWTH_BASE.multiply(it, MC).setScale(2, RoundingMode.HALF_UP) }
        return listOf(GROWTH_BASE) + grown
    }

    /** The chain-linked growth factor at each snapshot, starting at 1. */
    private fun factors(snapshots: List<ValuationSnapshot>): List<BigDecimal> =
        snapshots.zipWithNext().runningFold(BigDecimal.ONE) { factor, (start, end) ->
            val subPeriod = subPeriodFactor(start.marketValue, end.marketValue - end.externalCashFlow)
            if (subPeriod == null) factor else factor.multiply(subPeriod, MC)
        }

    /**
     * Growth from [vStart] to [vEndBeforeCf], the value before the closing cash flow. Null when
     * there is none to measure, and the growth so far carries over: with nothing or less
     * invested there is no stake to grow, and no stake can lose more than all of itself.
     */
    private fun subPeriodFactor(
        vStart: BigDecimal,
        vEndBeforeCf: BigDecimal
    ): BigDecimal? =
        if (vStart.signum() <= 0 || vEndBeforeCf.signum() < 0) {
            null
        } else {
            vEndBeforeCf.divide(vStart, SCALE, RoundingMode.HALF_UP)
        }
}
