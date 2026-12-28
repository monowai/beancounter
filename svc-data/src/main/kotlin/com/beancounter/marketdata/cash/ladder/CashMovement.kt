package com.beancounter.marketdata.cash.ladder

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import java.math.BigDecimal

/** The one rule for what a transaction does to a cash account, matching svc-position. */
object CashMovement {
    /**
     * What [trn] adds to [accountId]. The sign comes from the type, as a stored amount may carry
     * either. An FX purchase into the account adds the currency bought, and a deposit, withdrawal
     * or deduction moves only the account it is made on.
     */
    fun of(
        accountId: String,
        trn: Trn
    ): BigDecimal {
        val onAccount = trn.asset.id == accountId
        return when {
            boughtInto(accountId, trn) -> trn.quantity.abs()
            !TrnType.isCash(trn.trnType) -> signed(trn.trnType, trn.cashAmount)
            onAccount -> signed(trn.trnType, trn.quantity)
            else -> BigDecimal.ZERO
        }
    }

    /** Whether [trn] buys the currency of [accountId], so the money lands there. */
    fun boughtInto(
        accountId: String,
        trn: Trn
    ): Boolean = trn.trnType == TrnType.FX_BUY && trn.asset.id == accountId

    /** [amount] as [type] moves cash: in for a credit, out for a debit, and nothing for the rest. */
    fun signed(
        type: TrnType,
        amount: BigDecimal
    ): BigDecimal =
        when {
            TrnType.isCashCredited(type) -> amount.abs()
            TrnType.isCashDebited(type) -> amount.abs().negate()
            else -> BigDecimal.ZERO
        }
}