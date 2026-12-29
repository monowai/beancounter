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
 * @param isUnpaid whether units are held, or were when the day began, that no money ever came in for
 * @param growthValue [value], or what stands in for it on a day money moved: a holding without a price
 *   at its own last known one. Null when a holding never had one.
 */
internal class GrowthDay(
    val value: BigDecimal?,
    val flow: BigDecimal?,
    val valueBeforeFlow: BigDecimal?,
    val holdsUnits: Boolean,
    val growthValue: BigDecimal? = value,
    val isUnpaid: Boolean = false
)

private fun GrowthDay.addsUpToNothing(value: BigDecimal?) = holdsUnits && value?.signum() == 0

/**
 * Links the growth of one valued day to the next, starting at 1 at the close of the first day whose value is known.
 * What money met earlier on that day has nothing known before it to be measured from.
 *
 * A day whose value is not known has no growth to show, and growth runs from the known day before it to
 * the known day after. A day money moved on must be valued all the same (GIPS 2.A.23), so it is taken at
 * its [GrowthDay.growthValue]. Without that either, the money counts from the start of the gap: what
 * it met on its own day is not known. Growth cannot be linked across money whose amount is not known, but can
 * start after it.
 *
 * While there is no stake, at the start or once all of it was taken out, growth waits: shares that are paid for
 * days after they were bought are held against as much debt until then, and what they did in that time does not
 * count. It goes on from what it was at the close of the first day that money comes in from outside and leaves
 * something above nothing. What was dealt in but gone by the end of the day, or only cost something, was never a
 * stake: there is no growth to show until there is one.
 *
 * With a stake, less than nothing is no stake to grow, and nor are holdings that add up to nothing: shares
 * bought from a cash account no deposit was recorded in. A stake that falls to nothing is lost, and stays lost.
 */
internal class GrowthChain {
    /** Null once growth could not be measured: nothing later can be linked to the start. */
    private var factor: BigDecimal? = BigDecimal.ONE
    private var lastKnown: BigDecimal? = null
    private var flowsSince = BigDecimal.ZERO

    /** Whether there is anything to grow, and otherwise whether growth waits for money to come in. */
    private var hasStake = false
    private var hadStake = false
    private var isWaiting = false

    /** Whether money came in while it waited, on a day that has no value to start with. */
    private var isPaidUnseen = false

    /** The growth to the end of [day], the next in date order. Null when it cannot be told. */
    fun next(day: GrowthDay): BigDecimal? {
        val value = day.measuredValue
        if (waitsOn(day, value)) return startOrWait(day, value)
        // What came into an empty portfolio on a day without a price starts it anew on the first that has one.
        if (value == null && lastKnown?.signum() == 0) lastKnown = null
        if (!isMeasurable(day, value) || day.flow == null) factor = null
        grow(day, value)
        if (value?.signum() == 0 && !day.holdsUnits && !isLost) hasStake = false
        return factor.takeIf { day.value != null }.also { if (day.addsUpToNothing(value) && !isLost) factor = null }
    }

    private fun grow(
        day: GrowthDay,
        value: BigDecimal?
    ) {
        lastKnown?.let { from ->
            val flow = day.flow ?: BigDecimal.ZERO
            beforeFlow(day, flow, from, value)?.let(::growTo)
            flowsSince = flowsSince.add(flow)
        }
        value?.let { if (lastKnown == null) startFrom(it) else growTo(it) }
    }

    private fun waitsOn(
        day: GrowthDay,
        value: BigDecimal?
    ): Boolean {
        val isNoStake = value != null && (value.signum() < 0 || day.addsUpToNothing(value))
        val isUnmeasured = day.flow == null || day.isUnpaid || isNoStake
        return !hasStake && (isWaiting || isUnmeasured || day.cameFromNothing(value))
    }

    /** Whether there is something now, or was before the day's money, that came into nothing without any. */
    private fun GrowthDay.cameFromNothing(value: BigDecimal?): Boolean {
        val wasEmpty =
            if (lastKnown ==
                null
            ) {
                valueBeforeFlow?.signum() == 0
            } else {
                lastKnown?.signum() == 0 && flowsSince.signum() == 0
            }
        val isPaidIn = (flow?.signum() ?: 0) > 0
        return wasEmpty &&
            when {
                valueBeforeFlow != null && valueBeforeFlow.signum() != 0 -> true
                isPaidIn -> false
                else -> value?.let { it.signum() != 0 } ?: holdsUnits
            }
    }

    private fun startOrWait(
        day: GrowthDay,
        value: BigDecimal?
    ): BigDecimal? {
        lastKnown = null
        flowsSince = BigDecimal.ZERO
        if (hadStake && value?.signum() == 0 && !day.holdsUnits) return goOnFromNothing()
        val isPaid = isPaidUnseen || day.flow == null || day.flow.signum() > 0
        isPaidUnseen = isPaid && value == null
        isWaiting = !isPaid || value == null || value.signum() <= 0
        if (value == null || isWaiting) return null
        startFrom(value)
        return factor.takeIf { day.value != null }
    }

    /** What was owed is paid and nothing is left: growth is what it was when all was taken out. */
    private fun goOnFromNothing(): BigDecimal? {
        isWaiting = false
        isPaidUnseen = false
        startFrom(BigDecimal.ZERO)
        return factor
    }

    /** An older price stands in on a day that money moved, but nothing starts with one. */
    private val GrowthDay.measuredValue: BigDecimal?
        get() = value ?: growthValue.takeIf { flow?.signum() != 0 && (lastKnown?.signum() ?: 0) != 0 }

    private val isLost get() = factor?.signum() == 0

    private fun isMeasurable(
        day: GrowthDay,
        value: BigDecimal?
    ): Boolean =
        when {
            day.addsUpToNothing(value) -> isLost || (lastKnown?.signum() ?: 0) > 0
            else -> value == null || value.signum() >= 0
        }

    /** What was held before the day's flow; null when there was none, or it is not known. */
    private fun beforeFlow(
        day: GrowthDay,
        flow: BigDecimal,
        from: BigDecimal,
        value: BigDecimal?
    ): BigDecimal? =
        when {
            flow.signum() == 0 -> null
            day.valueBeforeFlow != null -> day.valueBeforeFlow
            from.signum() == 0 && flowsSince.signum() == 0 -> BigDecimal.ZERO
            else -> value?.subtract(flow)
        }

    /**
     * Money in is there from the start of a step, money out leaves at its end. A step that starts from
     * nothing has nothing to grow, so growth carries over; when it has something at its end that no money
     * was put in for, that has no start to be measured from. Less than nothing is no stake to grow.
     */
    private fun growTo(value: BigDecimal) {
        val from = lastKnown ?: return
        val growth =
            when {
                value.signum() < 0 || from.signum() < 0 -> null
                from.signum() == 0 -> BigDecimal.ONE.takeIf { isPaidFor(value) }
                flowsSince.signum() < 0 -> value.subtract(flowsSince).divide(from, MC)
                else -> value.divide(from.add(flowsSince), MC)
            }
        factor = growth?.let { factor?.multiply(it, MC) }
        startFrom(value)
    }

    private fun isPaidFor(value: BigDecimal) = value.signum() == 0 || flowsSince.signum() > 0

    private fun startFrom(value: BigDecimal) {
        hasStake = hasStake || value.signum() > 0
        hadStake = hadStake || hasStake
        lastKnown = value
        flowsSince = BigDecimal.ZERO
    }

    private companion object {
        val MC: MathContext = MathContext.DECIMAL128
    }
}