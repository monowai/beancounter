package com.beancounter.position.accumulation

import com.beancounter.common.model.Currency
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.cashMoved
import com.beancounter.common.model.cashRateFor
import com.beancounter.common.model.isReversal
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.marketvalue.AverageCost
import com.beancounter.position.marketvalue.CashCost
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Generic cash accumulation behaviour.
 *
 * These values are unreliable and need to be refactored.
 */
@Service
class CashAccumulator(
    val currencyResolver: CurrencyResolver,
    private val cashUtils: CashUtils = CashUtils()
) {
    private val cashCost = CashCost()
    private val averageCost = AverageCost()

    fun accumulate(
        cashPosition: Position,
        position: Position,
        trn: Trn
    ): Position {
        val signedQuantity = trn.cashMoved
        // A reversal comes off the side it was recorded on, so nothing is left of the two.
        when {
            TrnType.isCashCredited(trn.trnType) -> cashPosition.quantityValues.buy(signedQuantity)
            trn.isReversal -> cashPosition.quantityValues.refund(signedQuantity)
            else -> cashPosition.quantityValues.debit(signedQuantity)
        }

        // For cash transactions (DEPOSIT, WITHDRAWAL), the currency comes from the trade itself
        // since the asset IS the cash. For other transactions, use cashCurrency.
        val effectiveCashCurrency = trn.cashCurrency ?: trn.tradeCurrency

        // Snapshot cost is only relevant when this CashAccumulator call IS
        // the side that mutates the asset position — i.e. DEPOSIT /
        // WITHDRAWAL / DEDUCTION where the asset itself is being acted on
        // (cashPosition === position). For the cash-side leg of a BUY/SELL
        // the cashPosition is a separate cash asset and CashCost's zeros
        // are the right behaviour. Also requires the position's asset to
        // be non-cash (POLICY/RE), captured by either CashUtils.isCash or
        // a CASH market code (some test fixtures construct Assets without
        // setting category, so isCash alone is not enough).
        val isCashSide = cashPosition !== position
        val isCashAsset = cashUtils.isCashOrOnCashMarket(cashPosition.asset)
        val needsSnapshot = !isCashSide && !isCashAsset
        val movement = CashMovement(effectiveCashCurrency, trn, position, cashPosition, signedQuantity, needsSnapshot)
        Position.In.entries.forEach { applyPool(it, movement) }
        if (needsSnapshot && !cashPosition.quantityValues.hasPosition()) cashPosition.dateValues.closed = trn.tradeDate
        return position
    }

    private fun applyPool(
        pool: Position.In,
        movement: CashMovement
    ) {
        val moneyValues =
            currencyResolver.getMoneyValues(
                pool,
                movement.cashCurrency,
                movement.trn.portfolio,
                movement.position
            )
        val costBefore = moneyValues.costBasis
        val rate = movement.trn.cashRateFor(pool, moneyValues)
        cashCost.value(
            moneyValues,
            movement.cashPosition,
            movement.signedQuantity,
            rate,
            credits = TrnType.isCashCredited(movement.trn.trnType)
        )
        if (movement.applySnapshot) {
            // A non-cash account is paid into and out of at cost, which CashCost keeps none of.
            moneyValues.costBasis = costBefore plusKnown (movement.signedQuantity convertedAt rate)
            if (!movement.cashPosition.quantityValues.hasPosition()) moneyValues.realiseCost()
            averageCost.restate(movement.cashPosition, moneyValues)
        }
    }
}

/**
 * One cash movement as [CashAccumulator.accumulate] applies it to every currency
 * pool: the signed quantity moved on [cashPosition], in [cashCurrency], on behalf
 * of [position]. [applySnapshot] marks a non-cash asset whose cost is its balance.
 */
private class CashMovement(
    val cashCurrency: Currency,
    val trn: Trn,
    val position: Position,
    val cashPosition: Position,
    val signedQuantity: BigDecimal,
    val applySnapshot: Boolean
)