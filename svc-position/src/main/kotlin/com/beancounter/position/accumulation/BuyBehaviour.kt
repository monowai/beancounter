package com.beancounter.position.accumulation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.isAddedAtUnknownCost
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.marketvalue.AverageCost
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Optimized logic to accumulate a buy transaction into a position.
 * Uses BaseAccumulationStrategy to eliminate redundant currency resolution.
 */
@Service
class BuyBehaviour(
    currencyResolver: CurrencyResolver = CurrencyResolver(),
    val averageCost: AverageCost = AverageCost()
) : BaseAccumulationStrategy(currencyResolver) {
    override val supportedType: TrnType
        get() = TrnType.BUY

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        // Clear closed date if reopening a previously closed position
        if (position.dateValues.closed != null) {
            position.dateValues.closed = null
        }
        position.quantityValues.buy(trn.quantity)

        // Create optimized currency context once instead of 3 separate resolutions
        val currencyContext = createCurrencyContext(trn, position)
        val cost = trn.tradeAmount.takeUnless { trn.isAddedAtUnknownCost }

        // Apply buy updates across all currencies efficiently
        applyMultiCurrencyUpdate(currencyContext, trn) { moneyValues, rate ->
            updatePurchases(moneyValues, cost, rate, position)
        }

        // ADD maps to BuyBehaviour (see TrnBehaviourFactory). A composite ADD —
        // e.g. a CPF payslip contribution — carries a sub-account split that
        // must accrue onto the position breakdown, otherwise the rolled-up
        // total grows but the per-bucket balances (and the Medisave healthcare
        // reserve) drift. Mirrors DepositBehaviour. No-op for a plain BUY.
        val subAccounts = trn.subAccounts
        if (!subAccounts.isNullOrEmpty()) {
            subAccounts.forEach { (code, amount) ->
                position.subAccounts[code] =
                    (position.subAccounts[code] ?: BigDecimal.ZERO).add(amount)
            }
        }

        return position
    }

    private fun updatePurchases(
        moneyValues: com.beancounter.common.model.MoneyValues,
        tradeAmount: BigDecimal?,
        rate: BigDecimal?,
        position: Position
    ) {
        val purchaseAmount = tradeAmount convertedAt rate
        moneyValues.purchases = moneyValues.purchases plusKnown purchaseAmount
        moneyValues.costBasis = moneyValues.costBasis plusKnown purchaseAmount
        averageCost.restate(position, moneyValues)
    }
}