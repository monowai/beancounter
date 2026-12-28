package com.beancounter.position.accumulation

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.returned
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.plusKnown
import java.math.BigDecimal
import kotlin.reflect.KMutableProperty1

/**
 * Accrues a transaction's [amount], what it returned unless stated, onto one MoneyValues field, in
 * every reporting currency. Does NOT affect cost basis or position quantity.
 * Accumulator.accumulateCash() moves any cash.
 */
abstract class AmountBehaviour(
    currencyResolver: CurrencyResolver,
    private val accrues: KMutableProperty1<MoneyValues, BigDecimal?>,
    private val amount: (Trn) -> BigDecimal? = { it.returned }
) : BaseAccumulationStrategy(currencyResolver) {
    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        val currencyContext = createCurrencyContext(trn, position)
        applyMultiCurrencyUpdate(currencyContext, trn) { moneyValues, rate ->
            accrues.set(moneyValues, accrues.get(moneyValues) plusKnown (amount(trn) convertedAt rate))
        }
        return position
    }
}