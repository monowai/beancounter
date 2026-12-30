package com.beancounter.position.accumulation

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType

/**
 * The order trns accumulate in: trade date order, and [TrnType.sameDayOrder] within a trade
 * date, so a sale never accumulates before the purchase of the same day.
 *
 * An imported holding is an ADD whose cost date is before its trade date. It is owed dividends
 * from its cost date, so those dividends are dated before the ADD. In trade date order such a
 * dividend would open an empty position, and the ADD would then re-open it, clearing its cash
 * flows. Each one is moved to just after the ADD instead, so it accumulates onto the holding. The cash it
 * paid stays on its own date: a balance stated since already has it.
 *
 * Only those dividends move. The ADD, splits and every other trn stay in trade date order, so a
 * split before the ADD's trade date never applies to it.
 */
object AccumulationOrder {
    /** What of a trn accumulates at a time. */
    enum class Leg { ALL, HOLDING, CASH }

    /** [leg] of [trn], in its place. */
    data class Step(
        val trn: Trn,
        val leg: Leg = Leg.ALL
    )

    fun of(stored: List<Trn>): List<Step> {
        val trns = counted(stored)
        val moved = moved(trns)
        if (moved.isEmpty()) return trns.map(::Step)
        val following = moved.entries.groupBy({ it.value }, { Step(trns[it.key], Leg.HOLDING) })
        return trns.flatMapIndexed { index, trn ->
            if (index in moved) listOf(Step(trn, Leg.CASH)) else listOf(Step(trn)) + following[index].orEmpty()
        }
    }

    /**
     * [stored] in trade order, without what changes nothing: an entry to ignore, and a balance that a later one
     * of the same day corrects.
     */
    fun counted(stored: List<Trn>): List<Trn> {
        val trns = stored.filter { it.trnType != TrnType.IGNORE }.sortedWith(TrnType.inTradeOrder)
        val lastStated = trns.filter { it.trnType == TrnType.BALANCE }.associateBy(::accountAndDay)
        return trns.filter { it.trnType != TrnType.BALANCE || lastStated[accountAndDay(it)] === it }
    }

    private fun accountAndDay(trn: Trn) = Triple(trn.portfolio.id, trn.asset.id, trn.tradeDate)

    // The index of the ADD each moved dividend follows, by the dividend's index.
    private fun moved(trns: List<Trn>): Map<Int, Int> {
        val imports = trns.withIndex().filter { (_, trn) -> isImport(trn) }
        if (imports.isEmpty()) return emptyMap()
        return trns
            .withIndex()
            .filter { (_, trn) -> trn.trnType == TrnType.DIVI }
            .mapNotNull { (index, dividend) ->
                imports
                    .filter { (_, add) -> owes(add, dividend) }
                    .minByOrNull { (_, add) -> add.tradeDate }
                    ?.let { (addIndex, _) -> index to addIndex }
            }.toMap()
    }

    private fun isImport(trn: Trn): Boolean {
        val costDate = trn.costDate ?: return false
        return trn.trnType == TrnType.ADD && costDate < trn.tradeDate
    }

    // A dividend paid from the ADD's cost date up to, but not on, its trade date.
    private fun owes(
        add: Trn,
        dividend: Trn
    ): Boolean {
        val costDate = add.costDate ?: return false
        return add.asset.id == dividend.asset.id &&
            dividend.tradeDate >= costDate &&
            dividend.tradeDate < add.tradeDate
    }
}