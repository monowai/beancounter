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
        if (position.quantityValues.hasPosition()) {
            moneyValues.costBasis = moneyValues.costBasis plusKnown amount
        } else {
            moneyValues.realisedGain = moneyValues.realisedGain minusKnown amount
        }
        averageCost.restate(position, moneyValues)
    }
}