package com.beancounter.position.performance

import com.beancounter.common.model.Asset
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Positions
import java.time.LocalDate

/**
 * A holding a chart leaves out, from the day of its first entry to the day the last of its units went, if they did.
 *
 * @param next the day another holding of the asset starts, if one does. What the asset still pays before that is of
 *   this one.
 */
data class LeftOutTime(
    val asset: LeftOut,
    val from: LocalDate,
    val to: LocalDate? = null,
    val next: LocalDate? = null
) {
    val assetId: String get() = asset.assetId

    fun covers(day: LocalDate): Boolean = from <= day && (next == null || day < next || day == to)
}

/** Whether these cover [asset] on [day], given the units of it that are held by the entries of that day so far. */
internal fun List<LeftOutTime>.leaveOut(
    asset: Asset,
    day: LocalDate,
    positions: Positions
): Boolean =
    any { time ->
        // Units that come on the day the last ones went are another holding.
        time.assetId == asset.id && time.covers(day) && (day != time.next || !positions.holdAnew(asset, day))
    }

private fun Positions.holdAnew(
    asset: Asset,
    day: LocalDate
): Boolean = asset in this && getOrThrow(asset).run { heldFrom == day && soldOutSpans.lastOrNull()?.to == day }

/** From [from] on a chart leaves out [leftOut]. */
internal data class LeftOutFrom(
    val from: LocalDate,
    val leftOut: List<LeftOutTime>
)

/**
 * What a chart of these portfolios leaves out, each day by what was entered up to it: a holding whose cost is not
 * known by then in one of them is left out of all of them, for all the time that they held it together. Its cost
 * stays unknown until it is sold out. Of the days from [start] to [end], those on which that changes, with the first.
 */
internal fun List<List<ChartedAsset>>.leftOutBetween(
    start: LocalDate,
    end: LocalDate
): List<LeftOutFrom> {
    val together = flatMap { heldTogether() }
    val changes = together.flatMap { it.changes }.filter { it > start && it <= end }.toSortedSet()
    return (listOf(start) + changes)
        .map { day -> LeftOutFrom(day, together.filter { it.isUnknownOn(day) }.map { it.time }) }
        .fold(emptyList()) { kept, next -> if (kept.lastOrNull()?.leftOut == next.leftOut) kept else kept + next }
}

/** The times that portfolios held one asset that overlap, as one. */
private class Together(
    val time: LeftOutTime,
    private val times: List<HeldTime>
) {
    val changes = times.flatMap { it.unknown }

    fun isUnknownOn(day: LocalDate) = times.any { it.isUnknownOn(day) }
}

/** One [time] that the portfolio at [index] held [asset]. */
private class Held(
    val index: Int,
    val asset: LeftOut,
    val time: HeldTime
) {
    val end: LocalDate = time.to ?: LocalDate.MAX
}

private fun List<List<ChartedAsset>>.heldTogether(): List<Together> =
    flatMapIndexed { index, assets ->
        assets
            .filterNot { it.isCash || it.isOutside }
            .flatMap { asset -> asset.times.map { Held(index, asset.asset, it) } }
    }.groupBy { it.asset.assetId }
        .values
        .filter { held -> held.any { it.time.unknown.isNotEmpty() } }
        .flatMap { held -> held.sortedBy { it.time.from }.overlapping() }

private fun List<Held>.overlapping(): List<Together> {
    val runs = mutableListOf<MutableList<Held>>()
    forEach { next ->
        val run = runs.lastOrNull()
        if (run == null || next.comesAfter(run)) runs.add(mutableListOf(next)) else run.add(next)
    }
    return runs.mapIndexed { index, run ->
        val end = run.maxOf { it.end }.takeUnless { it == LocalDate.MAX }
        val next =
            runs
                .getOrNull(index + 1)
                ?.first()
                ?.time
                ?.from
        Together(LeftOutTime(run.first().asset, run.first().time.from, end, next), run.map { it.time })
    }
}

/** One that starts on the day [held] ends carries on, unless the only portfolio that had it then sold out of it. */
private fun Held.comesAfter(held: List<Held>): Boolean {
    val end = held.maxOf { it.end }
    return time.from > end || (time.from == end && held.all { it.end != end || it.index == index })
}