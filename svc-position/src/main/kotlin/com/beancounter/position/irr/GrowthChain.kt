package com.beancounter.position.irr

import java.math.BigDecimal
import java.math.MathContext

/**
 * One valued day as [GrowthChain] links it.
 *
 * @param value what is held is worth after the day's [flow]; null when it is not known
 * @param flow money in (positive) or out (negative) on the day; null when it is not known
 * @param valueBeforeFlow what was held before the flow, at the day's prices. Null takes the flow to
 *   have cost nothing: it is then the value less the flow.
 * @param holdsUnits whether anything is held, cash included, whatever it adds up to
 * @param carriedOn what the next day grows from: [value], and anything only counted from here on
 */
internal class GrowthDay(
    val value: BigDecimal?,
    val flow: BigDecimal?,
    val valueBeforeFlow: BigDecimal?,
    val holdsUnits: Boolean,
    val carriedOn: BigDecimal? = value
)

/**
 * Links the growth of one valued day to the next, starting at 1 on the first day whose value is known.
 *
 * A day whose value is not known has no growth to show, and growth runs from the known day before it to
 * the known day after. Money that came in or left between the two counts from the start of the gap: what
 * it met on its own day is not known. Growth cannot be linked across money whose amount is not known.
 *
 * Less than nothing is no stake to grow, and nor are holdings that add up to nothing: shares bought from a
 * cash account no deposit was recorded in. A stake that falls to nothing is lost, and stays lost.
 */
internal class GrowthChain {
    /** Null once growth could not be measured: nothing later can be linked to the start. */
    private var factor: BigDecimal? = BigDecimal.ONE
    private var lastKnown: BigDecimal? = null
    private var flowsSince = BigDecimal.ZERO

    /** The growth to the end of [day], the next in date order. Null when it cannot be told. */
    fun next(day: GrowthDay): BigDecimal? {
        if (!isMeasurable(day) || day.flow == null) factor = null
        lastKnown?.let { from ->
            val flow = day.flow ?: BigDecimal.ZERO
            beforeFlow(day, flow, from)?.let(::growTo)
            flowsSince = flowsSince.add(flow)
            day.value?.let(::growTo)
        }
        day.carriedOn?.let(::startFrom)
        return factor.takeIf { day.value != null }.also { if (day.addsUpToNothing && !isLost) factor = null }
    }

    private val isLost get() = factor?.signum() == 0

    private val GrowthDay.addsUpToNothing get() = holdsUnits && value?.signum() == 0

    private fun isMeasurable(day: GrowthDay): Boolean =
        when {
            day.addsUpToNothing -> isLost || (lastKnown?.signum() ?: 0) > 0
            else -> day.value == null || day.value.signum() >= 0
        }

    /** What was held before the day's flow; null when there was none, or it is not known. */
    private fun beforeFlow(
        day: GrowthDay,
        flow: BigDecimal,
        from: BigDecimal
    ): BigDecimal? =
        when {
            flow.signum() == 0 -> null
            day.valueBeforeFlow != null -> day.valueBeforeFlow
            from.signum() == 0 && flowsSince.signum() == 0 -> BigDecimal.ZERO
            else -> day.value?.subtract(flow)
        }

    /**
     * Money in is there from the start of a step, money out leaves at its end. A step that starts from
     * nothing has nothing to grow, so growth carries over. Less than nothing is no stake to grow.
     */
    private fun growTo(value: BigDecimal) {
        val from = lastKnown ?: return
        val growth =
            when {
                value.signum() < 0 -> null
                from.signum() == 0 -> BigDecimal.ONE
                flowsSince.signum() < 0 -> value.subtract(flowsSince).divide(from, MC)
                else -> value.divide(from.add(flowsSince), MC)
            }
        factor = growth?.let { factor?.multiply(it, MC) }
        startFrom(value)
    }

    private fun startFrom(value: BigDecimal) {
        lastKnown = value
        flowsSince = BigDecimal.ZERO
    }

    private companion object {
        val MC: MathContext = MathContext.DECIMAL128
    }
}