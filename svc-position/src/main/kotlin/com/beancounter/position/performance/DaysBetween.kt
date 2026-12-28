package com.beancounter.position.performance

import com.beancounter.common.utils.sumKnown
import com.beancounter.position.performance.cache.CachedSnapshot
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The days between a chart's dates that its growth turns on. Growth links one valued day to the next, and is
 * the same whichever days lie between, except in three cases:
 *
 * - it starts on the first day whose value is known, and so does a holding's first price;
 * - a day money moved on is valued at the last known price and rate, where it has none of its own;
 * - it cannot be told once the value was below nothing, and it can only have been where something is owed.
 */
internal object DaysBetween {
    /** The days to value as well, given portfolios valued on the same dates. None in the usual case. */
    fun toLookInto(perPortfolio: List<List<CachedSnapshot>>): List<LocalDate> {
        val totals = totalsOf(perPortfolio)
        val start = totals.indexOfFirst { it.value != null }
        if (start < 0) return emptyList()
        val lost = totals.drop(start).indexOfFirst { it.isNoStake }
        val end = if (lost < 0) totals.size else start + lost
        return (maxOf(start, 1) until end)
            .filter { it == start || totals[it].owes || totals[it].isStandIn }
            .flatMap { daysWithin(totals[it - 1].date, totals[it].date) }
    }

    /** The first day the portfolios' value is known. */
    fun startOf(perPortfolio: List<List<CachedSnapshot>>): LocalDate? =
        totalsOf(perPortfolio).firstOrNull { it.value != null }?.date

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

        private val marketValue = onDay.map { it.marketValue }.sumKnown()

        /** What growth takes the day at: a day money moved on has to be valued. */
        val value: BigDecimal? =
            marketValue
                ?: onDay.map { it.growthValue }.sumKnown().takeIf { onDay.any { it.externalCashFlow?.signum() != 0 } }

        /** Whether [value] is that of an earlier day's prices. */
        val isStandIn = marketValue == null && value != null

        /** Growth ends here, so no later day can change it. */
        val isNoStake = value != null && (value.signum() < 0 || (value.signum() == 0 && onDay.any { it.holdsUnits }))
    }
}