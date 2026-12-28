package com.beancounter.position.accumulation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.marketvalue.AverageCost
import org.springframework.stereotype.Service

/**
 * Logic to accumulate a split transaction event into a position.
 */
@Service
class SplitBehaviour(
    val currencyResolver: CurrencyResolver = CurrencyResolver(),
    val averageCost: AverageCost = AverageCost()
) : AccumulationStrategy {
    override val supportedType: TrnType
        get() = TrnType.SPLIT

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        position.quantityValues.applySplit(trn.quantity)
        Position.In.entries.forEach { bucket ->
            val currency = currencyResolver.resolve(bucket, trn.portfolio, trn.tradeCurrency)
            averageCost.restate(position, position.getMoneyValues(bucket, currency))
        }
        return position
    }
}
