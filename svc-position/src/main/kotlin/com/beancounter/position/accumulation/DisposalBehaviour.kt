package com.beancounter.position.accumulation

import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.MathUtils.Companion.add
import com.beancounter.common.utils.MathUtils.Companion.multiply
import com.beancounter.position.marketvalue.AverageCost
import java.math.BigDecimal

/**
 * Takes quantity out of a position, recording sales and realised gain and closing the position
 * when none remains. The disposal takes its share of the cost with it, so the cost basis stays
 * the cost of what is still held; a sale gains what it fetched less that share, so shares sold for
 * nothing lose all of it. A disposal of more than is held is rejected: a short position
 * needs its own accounting. Cash is not touched here: TrnType decides whether a type moves cash.
 */
abstract class DisposalBehaviour(
    currencyResolver: CurrencyResolver,
    private val averageCost: AverageCost
) : BaseAccumulationStrategy(currencyResolver) {
    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        val disposed = trn.quantity.abs()
        val held = position.quantityValues.dispose(disposed)

        // Create optimized currency context once instead of 3 separate resolutions
        val currencyContext = createCurrencyContext(trn, position)

        val relieved = mutableMapOf<String, BigDecimal>()
        applyMultiCurrencyUpdate(currencyContext, trn) { moneyValues, rate ->
            val cost = moneyValues.relieveCost(disposed, held)
            relieved[moneyValues.currency.code] = cost
            updateSales(moneyValues, trn, rate, position, cost)
        }
        if (trn.isTransferOut()) {
            position.recordTransferOut(trn, relieved)
        }

        return position
    }

    /** Shares moved elsewhere with no value stated. They leave at cost: neither gain nor loss. */
    private fun Trn.isTransferOut() = trnType == TrnType.REDUCE && tradeAmount.signum() == 0

    /** Returns the [relieved] cost, per currency, so the shares that left earned nothing. */
    private fun Position.recordTransferOut(
        trn: Trn,
        relieved: Map<String, BigDecimal>
    ) = distinctCurrencies().forEach { bucket ->
        val cost = relieved[getMoneyValues(bucket).currency.code] ?: BigDecimal.ZERO
        if (cost.signum() != 0) {
            cashFlowsIn(bucket).cashFlows.add(CashFlow(cost.toDouble(), trn.tradeDate))
        }
    }

    private fun updateSales(
        moneyValues: MoneyValues,
        trn: Trn,
        rate: BigDecimal,
        position: Position,
        relievedCost: BigDecimal
    ) {
        // multiply returns null only for a null amount; tradeAmount is never null.
        val saleAmount = checkNotNull(multiply(trn.tradeAmount, rate))
        moneyValues.sales = moneyValues.sales.add(saleAmount)

        if (!trn.isTransferOut()) {
            moneyValues.realisedGain = add(moneyValues.realisedGain, saleAmount.subtract(relievedCost))
        }

        if (!position.quantityValues.hasPosition()) {
            // Position is fully closed - reset all values and record closed date
            moneyValues.costBasis = ZERO
            moneyValues.costValue = ZERO
            moneyValues.averageCost = ZERO
            moneyValues.marketValue = ZERO
            moneyValues.unrealisedGain = ZERO
            position.quantityValues.resetTo(ZERO)
            position.dateValues.closed = trn.tradeDate
        }

        // If quantity changes, we need to update the cost Value
        moneyValues.costValue = averageCost.getCostValue(position, moneyValues)
    }
}