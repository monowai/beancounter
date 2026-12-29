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
 * @param marketValue total portfolio market value on this date (after any cash flow), null when it is not known
 * @param externalCashFlow net external cash flow since the previous snapshot (positive=deposit, negative=withdrawal)
 * @param holdsUnits whether anything is held, cash included, whatever it adds up to
 * @param valueBeforeFlow on a day with a cash flow, the value at this date's prices of what was held
 *   before it. Null takes the flow to have cost nothing: it is then the value less the flow.
 */
data class ValuationSnapshot(
    val date: LocalDate,
    val marketValue: BigDecimal?,
    val externalCashFlow: BigDecimal? = BigDecimal.ZERO,
    val holdsUnits: Boolean = false,
    val valueBeforeFlow: BigDecimal? = null,
    val growthValue: BigDecimal? = marketValue,
    val funding: Funding = Funding()
)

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
     * Calculate the cumulative TWR from a series of valuation snapshots.
     *
     * @param snapshots ordered by date, each with market value and optional external cash flow
     * @return cumulative TWR as a decimal (0.15 = 15% return), or null when it cannot be measured
     */
    fun calculate(snapshots: List<ValuationSnapshot>): BigDecimal? {
        if (snapshots.size < 2) return BigDecimal.ZERO
        return factors(
            listOf(GrowthRun(0, snapshots))
        ).last()?.subtract(BigDecimal.ONE)?.setScale(RESULT_SCALE, RoundingMode.HALF_UP)
    }

    /**
     * Calculate a Growth of $1,000 series from valuation snapshots.
     *
     * @param snapshots ordered by date
     * @return list of growth values, one per snapshot (starts at 1000). Null on a day
     *   whose value is not known, and from the first snapshot growth cannot be measured at: whatever
     *   follows would have no start to compare with.
     */
    fun calculateSeries(snapshots: List<ValuationSnapshot>): List<BigDecimal?> =
        calculateRuns(listOf(GrowthRun(0, snapshots)))

    /** [calculateSeries] of days whose holdings are not measured alike throughout; see [GrowthRun]. */
    fun calculateRuns(runs: List<GrowthRun<ValuationSnapshot>>): List<BigDecimal?> =
        factors(runs).map { it?.multiply(GROWTH_BASE, MC) }

    /** The chain-linked growth factor at each snapshot, starting at 1. */
    private fun factors(runs: List<GrowthRun<ValuationSnapshot>>): List<BigDecimal?> =
        runs.map { run -> GrowthRun(run.from, run.days.map { it.toGrowthDay() }) }.linked()

    private fun ValuationSnapshot.toGrowthDay() =
        GrowthDay(
            value = marketValue,
            flow = externalCashFlow,
            valueBeforeFlow = valueBeforeFlow,
            holdsUnits = holdsUnits,
            growthValue = growthValue,
            funding = funding
        )

    companion object {
        private const val RESULT_SCALE = 6
        private val MC = MathContext.DECIMAL128

        /** What every growth-of-1000 series starts at: the value of 1000 invested on the first date. */
        val GROWTH_BASE: BigDecimal = BigDecimal("1000")
    }
}