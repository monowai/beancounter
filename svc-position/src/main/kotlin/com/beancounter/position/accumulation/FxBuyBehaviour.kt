package com.beancounter.position.accumulation

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.cashRateFor
import com.beancounter.common.model.rateFor
import com.beancounter.position.marketvalue.CashCost
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * FX affects two position records.
 */
@Service
class FxBuyBehaviour(
    val currencyResolver: CurrencyResolver
) : AccumulationStrategy {
    private val cashCost = CashCost()

    override val supportedType: TrnType
        get() = TrnType.FX_BUY

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        position.quantityValues.buy(trn.quantity)
        Position.In.entries.forEach { pool ->
            cashCost.value(
                currencyResolver.getMoneyValues(pool, trn.tradeCurrency, trn.portfolio, position),
                position,
                trn.quantity,
                trn.rateFor(pool)
            )
        }
        val cashAsset = trn.cashAsset
        if (cashAsset != null) {
            handleCash(
                positions.getOrCreate(
                    cashAsset,
                    trn.tradeDate
                ),
                trn.cashCurrency
                    ?: throw BusinessException("FX transaction ${trn.id} has a cash asset but no cash currency"),
                trn
            )
        }

        return position
    }

    private fun handleCash(
        counterPosition: Position,
        cashCurrency: Currency,
        trn: Trn
    ) {
        // What was paid leaves the cash it settled from, however the amount was signed.
        counterPosition.quantityValues.debit(trn.cashAmount)
        val paid = trn.cashAmount.abs().negate()

        // Enable cost tracking for FX cash position
        Position.In.entries.forEach { pool ->
            val values = currencyResolver.getMoneyValues(pool, cashCurrency, trn.portfolio, counterPosition)
            cashCost.value(values, counterPosition, paid, trn.cashRateFor(pool, values))
        }
    }
}