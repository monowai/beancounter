package com.beancounter.position.irr

import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.utils.DateUtils
import org.apache.commons.math3.analysis.UnivariateFunction
import org.apache.commons.math3.analysis.solvers.BrentSolver
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.SortedMap
import kotlin.math.exp
import kotlin.math.expm1

/**
 * Money-weighted return of a series of dated cash flows, by the GIPS handbook: the rate at which
 * what came back repays what went in.
 *
 * Flows spanning [minHoldingDays] or more give a yearly rate, the XIRR. Shorter ones give the
 * return of the period itself, not annualised (provision 2.A.12), because a yearly rate turns a
 * short holding into an extreme figure. Both solve the same equation, with time measured as a
 * share of the span, so no span is too short to solve.
 */
@Service
class IrrCalculator(
    /** Days the cash flows must span to be annualised, read from `beancounter.irr` (default 365). */
    @param:Value("\${beancounter.irr:365}") val minHoldingDays: Int = 365,
    private val dateUtils: DateUtils
) {
    /**
     * The return of [periodicCashFlows], negative amounts being money put in, each day's netted
     * first. Null when there is none: every day nets to nothing, no money went in, or no rate makes
     * what came back repay it. It is -1 when money went in and none came back.
     */
    fun calculate(periodicCashFlows: PeriodicCashFlows): Double? {
        val net = periodicCashFlows.netByDay()
        val flows = net.filterValues { it.signum() != 0 }.toSortedMap()
        // The period runs from the first money moved, though that day may net to nothing.
        val first = periodicCashFlows.cashFlows.filter { it.amount != 0.0 }.minOfOrNull { it.date }
        if (first == null || flows.isEmpty()) return null
        val span = ChronoUnit.DAYS.between(first, net.lastKey())
        return when {
            span == 0L -> {
                calculateSimpleRoi(
                    periodicCashFlows
                ).takeIf { periodicCashFlows.cashFlows.any { it.amount < 0 } }
            }
            flows.values.all { it.signum() < 0 } -> {
                TOTAL_LOSS
            }
            flows.values.all { it.signum() > 0 } -> {
                null
            }
            else -> {
                annualised(logGrowth(flows, first, span), first, net.lastKey())
            }
        }
    }

    /** The return a log [growth] over the period comes to: a yearly one when the period is long enough. */
    private fun annualised(
        growth: Double?,
        first: LocalDate,
        last: LocalDate
    ): Double? {
        val years = if (ChronoUnit.DAYS.between(first, last) < minHoldingDays) 1.0 else yearsBetween(first, last)
        return growth?.let { expm1(it / years) }?.takeIf { it.isFinite() }
    }

    /** Gain over money put in, whenever each moved: the return when every flow is on one day. */
    fun calculateSimpleRoi(periodicCashFlows: PeriodicCashFlows): Double {
        val invested = -periodicCashFlows.cashFlows.filter { it.amount < 0 }.sumOf { it.amount }
        val returned = periodicCashFlows.cashFlows.filter { it.amount > 0 }.sumOf { it.amount }
        return if (invested == 0.0) 0.0 else (returned - invested) / invested
    }

    private fun yearsBetween(
        first: LocalDate,
        last: LocalDate
    ) = dateUtils.calculateYearFraction(first, last)

    /**
     * The log of the growth, over the [span] days from [first], that makes the [flows] of each day
     * worth nothing at the start. Null when no growth does.
     */
    private fun logGrowth(
        flows: SortedMap<LocalDate, BigDecimal>,
        first: LocalDate,
        span: Long
    ): Double? {
        val gain = flows.values.sumOf { it }.signum()
        if (gain == 0) return 0.0
        val amounts = flows.values.map { it.toDouble() }.toDoubleArray()
        val times = flows.keys.map { ChronoUnit.DAYS.between(first, it).toDouble() / span }.toDoubleArray()
        val signChanges = amounts.asSequence().zipWithNext().count { (one, next) -> one * next < 0 }
        return solve(amounts, times, side = gain, step = if (signChanges == 1) COARSE else FINE)
    }

    /**
     * The root nearest zero growth on the gain's [side], as several rates can fit flows that change
     * sign more than once, and on the other side only when there is none. Not when the first money came
     * out: a rate against the gain is then what the money received would have cost, and no return.
     */
    private fun solve(
        amounts: DoubleArray,
        times: DoubleArray,
        side: Int,
        step: Double
    ): Double? {
        val worth = PresentValue(amounts, times)
        val isPaidFirst = amounts.first() < 0
        return bracket(worth, side, step) ?: if (isPaidFirst) bracket(worth, -side, step) else null
    }

    /**
     * Walks away from zero in widening steps until the present value changes sign, and solves there. A step
     * can also go over two rates that both fit: the value then turns back towards where it came from, so
     * its turning point tells.
     */
    private fun bracket(
        worth: PresentValue,
        side: Int,
        firstStep: Double
    ): Double? {
        val direction = if (worth.at(0.0, side) < 0) -1 else 1
        val height = UnivariateFunction { direction * worth.at(it, side) }
        val slope = UnivariateFunction { direction * worth.slopeAt(it, side) }
        var near = 0.0
        var step = firstStep
        while (near < WIDEST) {
            val far = near + step
            val low =
                when {
                    height.value(far) <= 0 -> far
                    slope.value(near) < 0 && slope.value(far) > 0 -> solve(slope, near, far)
                    else -> null
                }
            if (low != null && height.value(low) <= 0) {
                return side * solve(height, near, low)
            }
            near = far
            step *= WIDEN
        }
        return null
    }

    /**
     * Where [function] is nothing between [from] and [to]. A solver keeps the solve it is on in fields, so
     * each solve has its own.
     */
    private fun solve(
        function: UnivariateFunction,
        from: Double,
        to: Double
    ): Double = BrentSolver(ACCURACY).solve(MAX_EVALUATIONS, function, from, to)

    /**
     * What flows of [amounts] at [times] are worth at the start, at a log growth so far from zero on one
     * side. Discounted to the first flow for a gain and to the last for a loss: the same sign and roots,
     * and the largest term never leaves the range of a Double.
     */
    private class PresentValue(
        private val amounts: DoubleArray,
        private val times: DoubleArray
    ) {
        fun at(
            distance: Double,
            side: Int
        ) = amounts.indices.sumOf { amounts[it] * exp(-distance * lag(it, side)) }

        /** How fast [at] rises with the distance. */
        fun slopeAt(
            distance: Double,
            side: Int
        ) = amounts.indices.sumOf { -lag(it, side) * amounts[it] * exp(-distance * lag(it, side)) }

        /** How far a flow is from the one it is discounted to: never less than nothing. */
        private fun lag(
            index: Int,
            side: Int
        ) = if (side > 0) times[index] - times.first() else times.last() - times[index]
    }

    companion object {
        private const val TOTAL_LOSS = -1.0
        private const val ACCURACY = 1e-14
        private const val MAX_EVALUATIONS = 1000

        // Log growth: a first step that cannot straddle two roots worth telling apart, and one for a single root.
        private const val FINE = 0.005
        private const val COARSE = 0.5
        private const val WIDEN = 1.05

        // Far enough for nearly all of a fortune lost, or a small one made, in the last days of many years.
        private const val WIDEST = 1_000_000.0
    }
}