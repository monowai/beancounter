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
 * @param valueBeforeFlow on a day with a cash flow, the value at this date's prices of what was held
 *   before it. Null takes the flow to have cost nothing: it is then the value less the flow.
 */
data class ValuationSnapshot(
    val date: LocalDate,
    val marketValue: BigDecimal,
    val externalCashFlow: BigDecimal = BigDecimal.ZERO,
    val holdsUnits: Boolean = false,
    val valueBeforeFlow: BigDecimal? = null
) {
    /**
     * Whether growth can be measured from here. Less than nothing is no stake to grow, and nor are
     * holdings that add up to nothing: shares bought from a cash account no deposit was recorded in.
     */
    val isMeasurable: Boolean
        get() = marketValue.signum() > 0 || (marketValue.signum() == 0 && !holdsUnits)
}

/**
 * Growth across the time up to one valuation.
 *
 * @param factor what everything held grew by; 1 at the first valuation, null when it cannot be measured
 * @param isStake whether there is money in it at the valuation: anything held, or more or less than nothing
 * @param isFunded whether money came in for what there is: only that is a stake to grow
 */
data class GrowthStep(
    val factor: BigDecimal?,
    val isStake: Boolean,
    val isFunded: Boolean
) {
    constructor(factor: BigDecimal?, value: BigDecimal, paidIn: BigDecimal, holdsUnits: Boolean) : this(
        factor = factor,
        isStake = holdsUnits || value.signum() != 0,
        isFunded = value.signum() > 0 && paidIn.signum() > 0
    )
}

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
        return factors(snapshots).last()?.subtract(BigDecimal.ONE)?.setScale(RESULT_SCALE, RoundingMode.HALF_UP)
    }

    /**
     * Calculate a Growth of $1,000 series from valuation snapshots.
     *
     * @param snapshots ordered by date
     * @return list of growth values, one per snapshot (starts at 1000), as [chain] says when it has none
     */
    fun calculateSeries(snapshots: List<ValuationSnapshot>): List<BigDecimal?> =
        factors(snapshots).map { it?.multiply(GROWTH_BASE, MC) }

    /** The chain-linked growth factor at each snapshot, starting at 1. */
    private fun factors(snapshots: List<ValuationSnapshot>): List<BigDecimal?> {
        if (snapshots.isEmpty()) return emptyList()
        val opening = if (snapshots.first().isMeasurable) BigDecimal.ONE else null
        val factors = listOf(opening) + snapshots.zipWithNext(::subPeriodFactor)
        return chain(
            snapshots.zip(factors) { day, factor ->
                GrowthStep(factor, day.marketValue, day.externalCashFlow, day.holdsUnits)
            }
        )
    }

    private fun subPeriodFactor(
        start: ValuationSnapshot,
        end: ValuationSnapshot
    ): BigDecimal? =
        if (end.isMeasurable) {
            subPeriodFactor(start.marketValue, end.marketValue, end.externalCashFlow, end.valueBeforeFlow)
        } else {
            null
        }

    companion object {
        private const val RESULT_SCALE = 6
        private val MC = MathContext.DECIMAL128

        /** What every growth-of-1000 series starts at: the value of 1000 invested on the first date. */
        val GROWTH_BASE: BigDecimal = BigDecimal("1000")

        /**
         * The growth factor at each of [steps], every step's own on top of those before.
         *
         * While there is no stake, at the start or once all of it was taken out, a purchase that is paid
         * for later only pauses growth: it is null until the close of the day the money comes in, and goes
         * on from what it was. Growth of a stake that cannot be measured is null for good, as whatever
         * follows would have no start to compare with.
         */
        fun chain(steps: List<GrowthStep>): List<BigDecimal?> {
            var growth: BigDecimal? = BigDecimal.ONE
            var hasStake = false
            var isPaused = false
            return steps.map { step ->
                val isUnmeasured = isPaused || step.factor == null
                if (!hasStake && isUnmeasured) {
                    isPaused = !step.isFunded
                    if (isPaused) return@map null
                } else {
                    growth = step.factor?.let { growth?.multiply(it, MC) }
                }
                hasStake = step.isStake
                growth
            }
        }

        /**
         * Growth from [opening] to [closing] across a day with [flow], as [TwrCalculator] describes.
         * With no [valueBeforeFlow] the flow is taken to have cost nothing. A step that starts from
         * nothing has nothing to grow, so growth carries over: money coming in is then measured from
         * the close of the day it arrives. Null when the value before the flow is less than nothing.
         */
        fun subPeriodFactor(
            opening: BigDecimal,
            closing: BigDecimal,
            flow: BigDecimal,
            valueBeforeFlow: BigDecimal? = null
        ): BigDecimal? {
            val before = valueBeforeFlow ?: costlessValueBeforeFlow(opening, closing, flow)
            return when {
                flow.signum() == 0 -> growth(opening, closing)
                before.signum() < 0 -> null
                before.signum() == 0 -> growth(opening, before)
                flow.signum() > 0 -> growth(opening, before).multiply(growth(before.add(flow), closing), MC)
                else -> growth(opening, before).multiply(growth(before, closing.subtract(flow)), MC)
            }
        }

        /**
         * The value before [flow] when nothing was lost in investing it: [closing] less the flow, or
         * nothing if nothing was held.
         */
        fun costlessValueBeforeFlow(
            opening: BigDecimal,
            closing: BigDecimal,
            flow: BigDecimal
        ): BigDecimal = if (opening.signum() == 0) BigDecimal.ZERO else closing.subtract(flow)

        private fun growth(
            from: BigDecimal,
            to: BigDecimal
        ): BigDecimal = if (from.signum() == 0) BigDecimal.ONE else to.divide(from, MC)
    }
}