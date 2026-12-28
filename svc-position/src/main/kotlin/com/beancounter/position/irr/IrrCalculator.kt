package com.beancounter.position.irr

import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.utils.DateUtils
import org.apache.commons.math3.analysis.UnivariateFunction
import org.apache.commons.math3.analysis.solvers.BrentSolver
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.absoluteValue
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
    private val solver = BrentSolver(ACCURACY)

    /**
     * The return of [periodicCashFlows], negative amounts being money put in. Null when there is
     * none: no money went in, or no rate makes what came back repay it. A total loss is -1.
     */
    fun calculate(periodicCashFlows: PeriodicCashFlows): Double? {
        val cashFlows = periodicCashFlows.cashFlows
        val first = cashFlows.filter { it.amount != 0.0 }.minOfOrNull { it.date }
        if (first == null || cashFlows.none { it.amount < 0 }) return null
        if (cashFlows.none { it.amount > 0 }) return TOTAL_LOSS

        val last = cashFlows.maxOf { it.date }
        if (last == first) return calculateSimpleRoi(periodicCashFlows)
        val growth = logGrowth(cashFlows, first, ChronoUnit.DAYS.between(first, last)) ?: return null
        val years = if (ChronoUnit.DAYS.between(first, last) < minHoldingDays) 1.0 else yearsBetween(first, last)
        return expm1(growth / years).takeIf { it.isFinite() }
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
     * The log of the growth, over the [span] days from [first], that makes [cashFlows] worth
     * nothing at the start. Each day's flows are netted. Null when no growth does.
     */
    private fun logGrowth(
        cashFlows: List<CashFlow>,
        first: LocalDate,
        span: Long
    ): Double? {
        val byDay = cashFlows.groupBy { it.date }.mapValues { (_, flows) -> flows.sumOf { it.amount } }.toSortedMap()
        // Flows that net to nothing leave floating-point dust, which is not a flow.
        val dust = cashFlows.sumOf { it.amount.absoluteValue } * DUST
        val flows = byDay.filterValues { it.absoluteValue > dust }
        val amounts = flows.values.toDoubleArray()
        val times = flows.keys.map { ChronoUnit.DAYS.between(first, it).toDouble() / span }.toDoubleArray()
        val signChanges = amounts.asSequence().zipWithNext().count { (one, next) -> one * next < 0 }
        val gain = amounts.sum()
        return when {
            signChanges == 0 -> null
            gain.absoluteValue <= dust -> 0.0
            else -> solve(amounts, times, side = if (gain > 0) 1 else -1, step = if (signChanges == 1) COARSE else FINE)
        }
    }

    /**
     * The root nearest zero growth on the gain's [side], as several rates can fit flows that change
     * sign more than once, and on the other side only when there is none.
     */
    private fun solve(
        amounts: DoubleArray,
        times: DoubleArray,
        side: Int,
        step: Double
    ): Double? {
        // Discounted to the first flow for a gain and to the last for a loss: the same sign and roots, and
        // the largest term never leaves the range of a Double.
        val presentValue =
            UnivariateFunction { growth ->
                val from = if (growth < 0) times.last() else 0.0
                amounts.indices.sumOf { amounts[it] * exp(growth * (from - times[it])) }
            }
        return bracket(presentValue, side, step) ?: bracket(presentValue, -side, step)
    }

    /** Walks away from zero in widening steps until [presentValue] changes sign, and solves there. */
    private fun bracket(
        presentValue: UnivariateFunction,
        side: Int,
        firstStep: Double
    ): Double? {
        var near = 0.0
        var step = firstStep
        val atZero = presentValue.value(near)
        while (near < WIDEST) {
            val far = near + step
            if (presentValue.value(side * far) * atZero <= 0) {
                return solver.solve(MAX_EVALUATIONS, presentValue, minOf(side * near, side * far), maxOf(side * near, side * far))
            }
            near = far
            step *= WIDEN
        }
        return null
    }

    companion object {
        private const val TOTAL_LOSS = -1.0
        private const val ACCURACY = 1e-14
        private const val DUST = 1e-12
        private const val MAX_EVALUATIONS = 1000

        // Log growth: a first step that cannot straddle two roots worth telling apart, and one for a single root.
        private const val FINE = 0.005
        private const val COARSE = 0.5
        private const val WIDEN = 1.05

        // Far enough for a holding bought and resold within days, years ago.
        private const val WIDEST = 10_000.0
    }
}
