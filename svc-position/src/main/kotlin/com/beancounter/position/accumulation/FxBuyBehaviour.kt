package com.beancounter.position.accumulation

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.rateFor
import com.beancounter.position.marketvalue.CashCost
import java.math.BigDecimal
import org.springframework.stereotype.Service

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
        cashCost.value(
            currencyResolver.getMoneyValues(
                Position.In.TRADE,
                trn.tradeCurrency,
                trn.portfolio,
                position
            ),
            position,
            trn.quantity,
            BigDecimal.ZERO
        )
        cashCost.value(
            currencyResolver.getMoneyValues(
                Position.In.BASE,
                trn.tradeCurrency,
                trn.portfolio,
                position
            ),
            position,
            trn.quantity,
            trn.tradeBaseRate
        )
        cashCost.value(
            currencyResolver.getMoneyValues(
                Position.In.PORTFOLIO,
                trn.tradeCurrency,
                trn.portfolio,
                position
            ),
            position,
            trn.quantity,
            trn.tradePortfolioRate
        )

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
            cashCost.value(
                currencyResolver.getMoneyValues(
                    pool,
                    cashCurrency,
                    trn.portfolio,
                    counterPosition
                ),
                counterPosition,
                paid,
                trn.rateFor(pool)
            )
        }
    }
}