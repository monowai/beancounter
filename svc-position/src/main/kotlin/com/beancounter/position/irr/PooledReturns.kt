package com.beancounter.position.irr

import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.knownIn
import com.beancounter.common.model.leavesOutDebt
import com.beancounter.common.model.withKnownCost
import com.beancounter.common.utils.CashUtils
import java.math.BigDecimal

/**
 * The IRR of several holdings taken together. It is worked out from all their cash flows at once: an
 * average of their own IRRs is no rate that anyone earned.
 *
 * Flows cover every time a holding was held, as the total gain does. Cash is not a holding, and one
 * without a price is left out: its flows without its value would count it as lost.
 */
class PooledReturns(
    private val positionIrr: PositionIrr
) {
    private val cashUtils = CashUtils()

    /**
     * Sets the IRR of each of [positions]' totals, except a TRADE total of mixed currencies. There is none where a
     * debt is left out.
     */
    fun total(positions: Positions) {
        val holdings = holdings(positions)
        positions.periodicCashFlows.cashFlows.addAll(
            pool(holdings.measuredIn(Position.In.BASE), Position.In.BASE).cashFlows
        )
        val views = positions.totals.filterKeys { it != Position.In.TRADE || !positions.isMixedCurrencies }
        val irrs = irrs(holdings, views.mapValues { it.value.currency.code })
        views.forEach { (view, total) -> total.irr = irrs[view].takeUnless { total.leftOut.leavesOutDebt() } }
    }

    /** [Positions.groupReturns] for [positions]. A group that a debt is left out of has none. */
    fun byGroup(positions: Positions): Map<GroupByPreference, Map<String, Map<Position.In, BigDecimal?>>> {
        val holdings = holdings(positions)
        return GroupByPreference.entries.associateWith { groupBy ->
            holdings.groupBy { groupBy.groupKey(it) }.mapValues { (_, group) ->
                irrs(group, Position.In.entries.associateWith { sharedCurrency(group, it) })
            }
        }
    }

    /**
     * The IRR of [holdings] in each view, solved once per currency, without those whose value is not
     * known, or whose cost is not: their cash flows are left out with them. Null in a view with no currency.
     */
    private fun irrs(
        holdings: List<Position>,
        currencies: Map<Position.In, String?>
    ): Map<Position.In, BigDecimal?> {
        val byCurrency = mutableMapOf<String, BigDecimal?>()
        return currencies.mapValues { (view, currency) ->
            currency?.let { byCurrency.getOrPut(it) { positionIrr.of(pool(holdings.measuredIn(view), view)) } }
        }
    }

    private fun List<Position>.measuredIn(view: Position.In) =
        knownIn(view).withKnownCost(view).counted.whereMoneyMoved(view)

    /**
     * The currency that the values in [view] are in, of those of [group] that count. Null when they are in
     * several, or when a debt does not count.
     */
    private fun sharedCurrency(
        group: List<Position>,
        view: Position.In
    ): String? {
        val currencies = group.measuredIn(view).map { it.getMoneyValues(view).currency.code }.distinct()
        return currencies.singleOrNull().takeUnless { group.knownIn(view).leftOut.leavesOutDebt() }
    }

    /** Without those that add nothing to the rest; all of them when none does. */
    private fun List<Position>.whereMoneyMoved(view: Position.In) = filter { it.addsTo(view) }.ifEmpty { this }

    /** Whether it is held, or money moved for it that was not all taken back the same day. */
    private fun Position.addsTo(view: Position.In): Boolean =
        quantityValues.hasPosition() ||
            cashFlowsIn(view).lifetime().let { flows ->
                !flows.isKnown || flows.netByDay().values.any { it.signum() != 0 }
            }

    private fun holdings(positions: Positions) = positions.positions.values.filterNot { cashUtils.isCash(it.asset) }

    private fun pool(
        holdings: List<Position>,
        view: Position.In
    ) = PeriodicCashFlows().apply {
        holdings.forEach { add(it.cashFlowsIn(view).lifetime()) }
    }
}