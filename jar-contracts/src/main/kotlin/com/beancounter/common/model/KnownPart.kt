package com.beancounter.common.model

import com.beancounter.common.utils.CashUtils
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
    val parts: Iterable<T>,
    private val value: (T) -> BigDecimal?,
    leftOut: (T) -> LeftOut,
    isHeld: (T) -> Boolean = { true }
) {
    val counted: List<T> = parts.filter { value(it) != null }

    val isEmpty: Boolean get() = parts.none()

    /** Empty when the total is complete. */
    val leftOut: List<LeftOut> = parts.filter { value(it) == null }.map(leftOut).merged()

    private val hasValue = this.leftOut.isEmpty() || counted.any(isHeld)

    /** What is held is worth. Null when it is all left out, or a debt is. */
    val total: BigDecimal? get() = if (leftOut.leavesOutDebt()) null else sumOfHeld(value)

    /** [figure] of each part that is counted, added up. Null when one of those is not known, or none counts. */
    fun sum(figure: (T) -> BigDecimal?): BigDecimal? =
        if (counted.isEmpty() && leftOut.isNotEmpty()) null else counted.map(figure).sumKnown()

    /** [figure] of each part that is counted and has it known, added up. Null when none has. */
    fun sumOfKnown(figure: (T) -> BigDecimal?): BigDecimal? {
        val known = counted.mapNotNull(figure)
        return if (known.isEmpty()) sum(figure) else known.sumKnown()
    }

    /** [sum] of a [figure] that only what is held has. Null when that is all left out. */
    fun sumOfHeld(figure: (T) -> BigDecimal?): BigDecimal? = if (hasValue) sum(figure) else null
}

/**
 * One entry an asset, out of every figure that any of them is out of: a total of several portfolios names it once.
 * The reason is the one that leaves out the most.
 */
fun Iterable<LeftOut>.merged(): List<LeftOut> =
    groupBy { it.assetId }.values.map { entries ->
        val most = entries.firstOrNull { it.hidesValue } ?: entries.minBy { it.reason }
        most.copy(figures = entries.flatMap { it.figures }.toSortedSet())
    }

/** What these holdings come to in [view]. */
fun Iterable<Position>.knownIn(view: Position.In): KnownPart<Position> =
    KnownPart(
        parts = filter { it.moneyValues.containsKey(view) },
        value = { it.getMoneyValues(view).marketValue },
        leftOut = LeftOut::of,
        isHeld = { it.isHeldIn(view) }
    )

/**
 * Those that count whose cost, and so whose gain, is known in [view]; [KnownPart.leftOut] names the others.
 * Cost, gain and return are of these alone.
 */
fun KnownPart<Position>.withKnownCost(view: Position.In): KnownPart<Position> =
    if (counted.isEmpty()) {
        this
    } else {
        KnownPart(
            parts = counted,
            value = { it.getMoneyValues(view).takeIf(MoneyValues::isCostKnown)?.marketValue },
            leftOut = { LeftOut.of(it.asset, LeftOut.Reason.NO_COST) }
        )
    }

/** Those that count but for one whose change on the day is not known; see [Position.isChangeLeftOut]. */
fun KnownPart<Position>.withKnownChange(view: Position.In): KnownPart<Position> =
    if (counted.none { it.isChangeLeftOut }) {
        this
    } else {
        KnownPart(
            parts = counted,
            value = { holding -> holding.getMoneyValues(view).marketValue.takeUnless { holding.isChangeLeftOut } },
            leftOut = LeftOut::ofChange,
            isHeld = { it.isHeldIn(view) }
        )
    }

/** Whether this holds anything: one stated at zero, or sold out of, is no more than history. */
fun Position.isHeldIn(view: Position.In): Boolean =
    quantityValues.hasPosition() || moneyValues[view]?.marketValue?.signum() != 0

/** Whether nothing was ever held or paid here, as when all it has is a balance of nothing: it tells nothing. */
fun Position.isBlankIn(view: Position.In): Boolean {
    val values = getMoneyValues(view)
    val money = values.run { listOf(purchases, sales, dividends, expenses, realisedGain) }
    return !isHeldIn(view) && money.all { it?.signum() == 0 }
}

/** Whether this holds anything at a cost that is known: performance leaves out the others. */
fun Position.isMeasuredIn(view: Position.In): Boolean =
    isHeldIn(view) && (CashUtils().isCash(asset) || moneyValues[view]?.isPaidInKnown() == true)

/** The ids of the assets held: what is kept outside these positions of any other asset is not in them yet. */
fun Positions.heldAssetIds(view: Position.In): Set<String> =
    positions.values
        .filter { it.isHeldIn(view) }
        .map { it.asset.id }
        .toSet()

/** What these parts of holdings, each with its value, come to. */
fun Iterable<Pair<Position, BigDecimal?>>.known(): KnownPart<Pair<Position, BigDecimal?>> =
    KnownPart(parts = this, value = { it.second }, leftOut = { LeftOut.of(it.first) })