package com.beancounter.position.performance

import com.beancounter.common.model.LeftOut
import java.math.BigDecimal

/**
 * One day of a chart, for whether it says anything.
 *
 * @param holdsUnits whether anything is held that growth measures
 * @param leftOutHeld the assets held that it leaves out
 * @param paidIn what was paid in so far for what it measures
 */
internal class ChartDay(
    val holdsUnits: Boolean,
    val leftOutHeld: Set<String>,
    val paidIn: BigDecimal?
)

/**
 * What the days of a chart can say when growth leaves out holdings. On a day that holds nothing else there is no
 * growth to tell of, and what was paid in is only known once money of the rest moved. Only the days up to it
 * count for that: what is bought later does not change what a day says.
 */
internal class ChartDays(
    private val days: List<ChartDay>
) {
    private val firstMeasured = days.indexOfFirst { it.holdsUnits || it.paidIn?.signum() != 0 }
    private val firstMoney = days.indexOfFirst { it.paidIn?.signum() != 0 }
    private val firstLeftOut = days.indexOfFirst { it.leftOutHeld.isNotEmpty() }

    /** Whether any day has something of its own to measure: units, or money that moved. */
    val isMeasured = firstMeasured >= 0

    fun tellGrowth(day: Int): Boolean =
        when {
            days[day].holdsUnits -> true
            days[day].leftOutHeld.isNotEmpty() -> false
            // Nothing is held: the start of a chart, unless all there was by then was left out.
            else -> !heldLeftOutBy(day) || firstMeasured in 0..day
        }

    /** Whether anything was held by then that is left out. */
    fun heldLeftOutBy(day: Int): Boolean = firstLeftOut in 0..day

    fun tellMoney(day: Int): Boolean = tellGrowth(day) || firstMoney in 0..day

    /**
     * Those of [leftOut] a chart names for these [shown] days: what is outside every chart only when it was all
     * there was on one of them.
     */
    fun naming(
        leftOut: List<LeftOut>,
        shown: List<Int>
    ): List<LeftOut> {
        val alone = shown.filterNot(::tellGrowth).flatMap { days[it].leftOutHeld }.toSet()
        return leftOut.filter { !it.isOutside || it.assetId in alone }
    }

    private val LeftOut.isOutside get() = reason == LeftOut.Reason.NOT_MEASURED
}