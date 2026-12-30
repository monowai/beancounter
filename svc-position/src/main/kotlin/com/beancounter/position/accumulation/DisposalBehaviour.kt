package com.beancounter.position.accumulation

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.plusKnown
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

        val relieved = mutableMapOf<String, BigDecimal?>()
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
        relieved: Map<String, BigDecimal?>
    ) = distinctCurrencies().forEach { bucket ->
        cashFlowsIn(bucket).add(relieved[getMoneyValues(bucket).currency.code], trn.tradeDate)
    }

    private fun updateSales(
        moneyValues: MoneyValues,
        trn: Trn,
        rate: BigDecimal?,
        position: Position,
        relievedCost: BigDecimal?
    ) {
        val saleAmount = trn.tradeAmount convertedAt rate
        moneyValues.sales = moneyValues.sales plusKnown saleAmount

        if (!trn.isTransferOut()) {
            moneyValues.realisedGain = moneyValues.realisedGain plusKnown (saleAmount minusKnown relievedCost)
        }

        if (!position.quantityValues.hasPosition()) {
            // Position is fully closed - reset all values and record closed date
            moneyValues.costBasis = ZERO
            moneyValues.marketValue = ZERO
            moneyValues.unrealisedGain = ZERO
            position.quantityValues.resetTo(ZERO)
            position.dateValues.closed = trn.tradeDate
        }

        averageCost.restate(position, moneyValues)
    }
}