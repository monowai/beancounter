package com.beancounter.common.model

import com.beancounter.common.utils.sumKnown
import java.math.BigDecimal

/**
 * The part of a total that is known: the [parts] that have a [value], added up, and the others named in
 * [leftOut]. Whatever is totalled over the same parts leaves out the same ones, so a gain is that of
 * what the value counts.
 *
 * [isHeld] is false for a part that is no more than history: what it gained counts, but it has no value to
 * stand for what is held.
 */
class KnownPart<T>(
    parts: Iterable<T>,
    private val value: (T) -> BigDecimal?,
    leftOut: (T) -> LeftOut,
    isHeld: (T) -> Boolean = { true }
) {
    val counted: List<T> = parts.filter { value(it) != null }

    /** Empty when the total is complete. */
    val leftOut: List<LeftOut> = parts.filter { value(it) == null }.map(leftOut).merged()

    private val hasValue = this.leftOut.isEmpty() || counted.any(isHeld)

    /** What is held is worth. Null when it is all left out. */
    val total: BigDecimal? get() = sumOfHeld(value)

    /** [figure] of each part that is counted, added up. Null when one of those is not known, or none counts. */
    fun sum(figure: (T) -> BigDecimal?): BigDecimal? =
        if (counted.isEmpty() && leftOut.isNotEmpty()) null else counted.map(figure).sumKnown()

    /** [sum] of a [figure] that only what is held has. Null when that is all left out. */
    fun sumOfHeld(figure: (T) -> BigDecimal?): BigDecimal? = if (hasValue) sum(figure) else null
}

/** One entry an asset: a total of several portfolios leaves it out once. */
fun Iterable<LeftOut>.merged(): List<LeftOut> = distinctBy { it.assetId }

/** What these holdings come to in [view]. */
fun Iterable<Position>.knownIn(view: Position.In): KnownPart<Position> =
    KnownPart(
        parts = filter { it.moneyValues.containsKey(view) },
        value = { it.getMoneyValues(view).marketValue },
        leftOut = LeftOut::of,
        isHeld = { it.isHeldIn(view) }
    )

/** Whether this holds anything: one stated at zero, or sold out of, is no more than history. */
private fun Position.isHeldIn(view: Position.In): Boolean =
    quantityValues.hasPosition() || moneyValues[view]?.marketValue?.signum() != 0

/** The ids of the assets held: what is kept outside these positions of any other asset is not in them yet. */
fun Positions.heldAssetIds(view: Position.In): Set<String> =
    positions.values
        .filter { it.isHeldIn(view) }
        .map { it.asset.id }
        .toSet()

/** What these parts of holdings, each with its value, come to. */
fun Iterable<Pair<Position, BigDecimal?>>.known(): KnownPart<Pair<Position, BigDecimal?>> =
    KnownPart(parts = this, value = { it.second }, leftOut = { LeftOut.of(it.first) })