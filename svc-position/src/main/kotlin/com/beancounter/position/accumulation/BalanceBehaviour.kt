package com.beancounter.position.accumulation

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.rateFor
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.marketvalue.CashCost
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Logic to Add a balance transaction into a position.
 * These are psuedo cash transactions that do not support cashAssetId.
 */
@Service
class BalanceBehaviour(
    val currencyResolver: CurrencyResolver,
    private val cashUtils: CashUtils = CashUtils()
) : AccumulationStrategy {
    private val cashCost = CashCost()
    override val supportedType: TrnType
        get() = TrnType.BALANCE

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        val moved = trn.tradeAmount.subtract(position.quantityValues.getTotal())
        position.quantityValues.resetTo(trn.tradeAmount)
        // Composite policies (CPF / ILP / generic pension) carry a per-bucket
        // map on the BALANCE trn. Snapshot semantics: overwrite (not add) so
        // re-running with a fresh balance replaces the previous snapshot,
        // mirroring the absolute quantity above.
        val subAccounts = trn.subAccounts
        if (!subAccounts.isNullOrEmpty()) {
            position.subAccounts.clear()
            position.subAccounts.putAll(subAccounts)
        }
        if (cashUtils.isCash(position.asset)) {
            Position.In.entries.forEach {
                cashCost.value(valuesIn(it, trn, position), position, moved, trn.rateFor(it))
            }
        } else {
            val paidIn = Position.In.entries.associateWith { restateCost(valuesIn(it, trn, position), trn, it) }
            position.distinctCurrencies().forEach { position.cashFlowsIn(it).add(paidIn[it]?.negate(), trn.tradeDate) }
        }
        return position
    }

    private fun valuesIn(
        pool: Position.In,
        trn: Trn,
        position: Position
    ) = currencyResolver.getMoneyValues(pool, trn.tradeCurrency, trn.portfolio, position)

    /**
     * Moves the cost of a non-cash holding to what [trn] states, and returns the money that came in with
     * it: only a rise in cost was paid in, so stating the same balance again buys nothing.
     */
    private fun restateCost(
        moneyValues: MoneyValues,
        trn: Trn,
        pool: Position.In
    ): BigDecimal? {
        val cost = snapshotCost(trn.tradeAmount, trn.contribution, trn.rateFor(pool), moneyValues.costBasis)
        val paidIn = cost minusKnown moneyValues.costBasis
        if (paidIn == null || paidIn.signum() > 0) {
            moneyValues.purchases = moneyValues.purchases plusKnown paidIn
        } else {
            moneyValues.sales = moneyValues.sales minusKnown paidIn
        }
        moneyValues.costBasis = cost
        moneyValues.costValue = cost
        moneyValues.averageCost = BigDecimal.ONE
        return paidIn
    }

    /**
     * Non-cash BALANCE cost basis.
     *
     * A BALANCE is a snapshot of a contribution-driven account (CPF, pension):
     * its increase between snapshots is mostly FRESH PRINCIPAL (contributions),
     * not market gain. Pinning cost at the first snapshot and treating every
     * later rise as gain therefore reports absurd growth (e.g. +3340%).
     *
     * Instead:
     * - First snapshot: cost = market value, so the starting balance is the
     *   principal and gain = 0 (no phantom 100% gain on a freshly linked
     *   position).
     * - Later snapshots: grow cost by the [contribution] recognised since the
     *   prior snapshot (supplied by svc-data from the asset's contribution
     *   config), so only interest surfaces as unrealised gain. Capped at the
     *   current market value so an over-stated contribution estimate can't
     *   show a phantom loss. When no contribution is supplied, cost tracks the
     *   balance (gain = 0) — never a phantom gain.
     */
    private fun snapshotCost(
        tradeAmount: BigDecimal,
        contribution: BigDecimal?,
        rate: BigDecimal?,
        priorCostBasis: BigDecimal?
    ): BigDecimal? {
        val marketValue = (tradeAmount convertedAt rate)?.abs()
        if (priorCostBasis?.signum() == 0 || contribution == null) return marketValue
        val contributed = (contribution convertedAt rate)?.abs()
        return bothKnown(priorCostBasis plusKnown contributed, marketValue, BigDecimal::min)
    }
}