package com.beancounter.position.marketvalue

import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.GroupTotals
import com.beancounter.common.model.KnownPart
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.isBlankIn
import com.beancounter.common.model.knownIn
import com.beancounter.common.model.leavesOutDebt
import com.beancounter.common.model.merged
import com.beancounter.common.model.withKnownChange
import com.beancounter.common.model.withKnownCost
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.valuation.gainOnDay
import com.beancounter.position.valuation.gainOnDayValue
import java.math.BigDecimal

private val cashUtils = CashUtils()

/** What these holdings come to in [view], which is in [currency]: the one rule for a whole and for a group of it. */
internal fun Collection<Position>.totalsIn(
    view: Position.In,
    currency: Currency
): Totals {
    val holdings = filterNot { it.isBlankIn(view) }
    val (cash, investments) =
        holdings.partition { cashUtils.isCash(it.asset) }.let { (cash, others) ->
            cash.knownIn(view) to others.knownIn(view)
        }
    val all = holdings.knownIn(view)
    val measured = investments.withKnownCost(view)
    val dividends = { holding: Position -> holding.getMoneyValues(view).dividends }
    return Totals(
        currency,
        marketValue = all.total,
        // What was paid in is known without what came back, which the gain needs too.
        purchases =
            investments.sumOfKnown { holding ->
                holding.getMoneyValues(view).takeIf(MoneyValues::isPaidInKnown)?.purchases
            },
        sales = investments.sumOfKnown { it.getMoneyValues(view).sales },
        cash = cash.total,
        income = income(all, investments, cash, dividends),
        gain = measured.sum { it.getMoneyValues(view).totalGain },
        gainOnDay = gainOnDay(view),
        gainOnDayValue = gainOnDayValue(view),
        costValue = all.withKnownCost(view).sum { it.getMoneyValues(view).costValue },
        realisedGain = measured.sum { it.getMoneyValues(view).realisedGain },
        unrealisedGain = measured.sum { it.getMoneyValues(view).unrealisedGain },
        leftOut =
            (
                all.leftOut + measured.leftOut + investments.withKnownChange(view).leftOut +
                    holdings.filter { dividends(it) == null }.map { LeftOut.ofIncome(it.asset) }
            ).merged()
    )
}

/** The share of all that is held that these are, from their own; see [MoneyValues.weight]. */
internal fun Collection<Position>.weightIn(view: Position.In): BigDecimal? =
    knownIn(view).run { if (leftOut.leavesOutDebt()) null else sumOfHeld { it.getMoneyValues(view).weight } }

/** The view whose values the totals of [view] add up: trade values of several currencies cannot be. */
internal fun Positions.viewOfTotals(view: Position.In): Position.In =
    if (view == Position.In.TRADE && isMixedCurrencies) Position.In.BASE else view

/** [Positions.groupTotals], once these are valued. */
internal fun Positions.totalsByGroup(): Map<GroupByPreference, Map<String, GroupTotals>> =
    GroupByPreference.entries.associateWith { groupBy ->
        positions.values.groupBy(groupBy::groupKey).mapValues { (key, group) ->
            val returns = groupReturns[groupBy]?.get(key).orEmpty()
            val held = group.filter { it.quantityValues.hasPosition() }
            val traded = held.filterNot { cashUtils.isCash(it.asset) || it.asset.assetCategory.id == AssetCategory.RE }

            fun totalsOf(part: List<Position>) = part.inEachView(this, returns)
            GroupTotals(
                all = totalsOf(group),
                held = if (held.size == group.size) null else totalsOf(held),
                traded = if (traded.size == held.size) null else totalsOf(traded)
            )
        }
    }

private fun List<Position>.inEachView(
    whole: Positions,
    returns: Map<Position.In, BigDecimal?>
): Map<Position.In, Totals> =
    if (isEmpty()) {
        emptyMap()
    } else {
        Position.In.entries.associateWith { view ->
            val from = whole.viewOfTotals(view)
            totalsIn(from, first().getMoneyValues(from).currency).apply {
                irr = returns[from]
                weight = weightIn(from)
            }
        }
    }

/**
 * What was earned, by what has no value too: it came at the rate of its own day, so it needs no price. That there
 * was none is known of cash when it is all that is held. Beside holdings with an income that is not known, it says
 * nothing of them.
 */
private fun income(
    all: KnownPart<Position>,
    investments: KnownPart<Position>,
    cash: KnownPart<Position>,
    dividends: (Position) -> BigDecimal?
): BigDecimal? {
    val known =
        all.parts
            .mapNotNull(dividends)
            .takeIf { it.isNotEmpty() }
            ?.sumKnown()
    val isCashAlone = investments.isEmpty && cash.parts.all { dividends(it)?.signum() == 0 }
    return when {
        isCashAlone -> BigDecimal.ZERO
        known?.signum() == 0 && investments.parts.all { dividends(it) == null } -> null
        else -> known
    }
}