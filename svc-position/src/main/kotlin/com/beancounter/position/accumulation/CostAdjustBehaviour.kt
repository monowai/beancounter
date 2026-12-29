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
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Adjusts the cost basis of an existing position without changing quantity or cash.
 *
 * Use cases:
 * - Return of capital distributions (reduces cost basis)
 * - Cost basis corrections
 * - Wash sale adjustments
 *
 * A positive tradeAmount increases cost basis, negative decreases it. With nothing held there is
 * no cost to carry the change, so all of it is realised: a loss when positive, a gain when negative.
 * Cost never goes below zero: capital returned beyond it is a realised gain (IRS Publication 550).
 */
@Service
class CostAdjustBehaviour(
    currencyResolver: CurrencyResolver = CurrencyResolver(),
    private val averageCost: AverageCost = AverageCost()
) : BaseAccumulationStrategy(currencyResolver) {
    override val supportedType: TrnType
        get() = TrnType.COST_ADJUST

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        val currencyContext = createCurrencyContext(trn, position)

        applyMultiCurrencyUpdate(currencyContext, trn) { moneyValues, rate ->
            adjustCostBasis(moneyValues, trn.tradeAmount, rate, position)
        }

        return position
    }

    private fun adjustCostBasis(
        moneyValues: MoneyValues,
        tradeAmount: BigDecimal,
        rate: BigDecimal?,
        position: Position
    ) {
        val amount = tradeAmount convertedAt rate
        val cost = moneyValues.costBasis plusKnown amount
        if (!position.quantityValues.hasPosition()) {
            moneyValues.realisedGain = moneyValues.realisedGain minusKnown amount
        } else {
            // Only what comes back can be more than was paid, whether or not that is known.
            val isAdded = moneyValues.costBasis == null && tradeAmount.signum() >= 0
            moneyValues.costBasis = cost?.max(BigDecimal.ZERO)
            if (!isAdded) moneyValues.realisedGain = moneyValues.realisedGain minusKnown cost?.min(BigDecimal.ZERO)
        }
        averageCost.restate(position, moneyValues)
    }
}