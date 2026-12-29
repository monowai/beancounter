package com.beancounter.position.performance

import com.beancounter.common.utils.sumKnown
import com.beancounter.position.performance.cache.CachedSnapshot
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The days between a chart's dates that its growth turns on. Growth links one valued day to the next, and is
 * the same whichever days lie between, except in three cases:
 *
 * - it starts on the first day whose value is known, whether the days before it are not known or empty;
 * - a day money moved on is valued at the last known price and rate, where it has none of its own;
 * - it cannot be told once the value was below nothing, and it can only have been where something is owed.
 */
internal object DaysBetween {
    /** The days to value as well, given portfolios valued on the same dates. None in the usual case. */
    fun toLookInto(perPortfolio: List<List<CachedSnapshot>>): List<LocalDate> {
        val totals = totalsOf(perPortfolio)
        val starts = totals.starts()
        val start = totals.indexOfFirst { it.measured != null }
        if (start < 0) return emptyList()
        val staked = totals.indexOfFirst { (it.value?.signum() ?: 0) > 0 }
        val isLost = { day: Int -> totals[day].isNoStake && totals[day - 1].value?.signum() != 0 }
        val end = totals.indices.firstOrNull { staked in 0..<it && isLost(it) } ?: totals.size
        return (maxOf(start, 1) until end)
            .filter { it in starts || totals[it].owes || totals[it].isStandIn }
            .flatMap { daysWithin(totals[it - 1].date, totals[it].date) }
    }

    /** The days growth starts on: each first known one after days that are not, with nothing known before those. */
    fun startsOf(perPortfolio: List<List<CachedSnapshot>>): List<LocalDate> =
        totalsOf(perPortfolio).let { totals -> totals.starts().map { totals[it].date } }

    private fun List<Total>.starts(): Set<Int> {
        var hadValue = false
        return indices
            .filter { day ->
                val isStart = !hadValue && this[day].measured != null && getOrNull(day - 1)?.measured == null
                this[day].value?.takeIf { hadValue || this[day].measured != null }?.let { hadValue = it.signum() != 0 }
                isStart
            }.toSet()
    }

    private fun totalsOf(perPortfolio: List<List<CachedSnapshot>>): List<Total> {
        val held = perPortfolio.filter { it.isNotEmpty() }
        return held
            .firstOrNull()
            .orEmpty()
            .indices
            .map { day -> Total(held.map { it[day] }) }
    }

    private fun daysWithin(
        from: LocalDate,
        to: LocalDate
    ): List<LocalDate> = generateSequence(from.plusDays(1)) { it.plusDays(1) }.takeWhile { it < to }.toList()

    private class Total(
        onDay: List<CachedSnapshot>
    ) {
        val date: LocalDate = onDay.first().valuationDate
        val owes = onDay.any { it.owes }

        val measured = onDay.map { it.measuredValue }.sumKnown()

        /** What growth takes the day at: a day money moved on has to be valued. */
        val value: BigDecimal? =
            measured
                ?: onDay.map { it.growthValue }.sumKnown().takeIf { onDay.any { it.externalCashFlow?.signum() != 0 } }

        /** Whether [value] is that of an earlier day's prices. */
        val isStandIn = measured == null && value != null

        /** Growth ends here if there was a stake, so no later day can change it. */
        val isNoStake = value != null && (value.signum() < 0 || (value.signum() == 0 && onDay.any { it.holdsUnits }))
    }
}