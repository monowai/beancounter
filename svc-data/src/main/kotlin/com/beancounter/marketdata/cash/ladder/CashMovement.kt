package com.beancounter.marketdata.cash.ladder

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.signed
import java.math.BigDecimal

/** The one rule for what a transaction does to a cash account, matching svc-position. */
object CashMovement {
    /**
     * What [trn] adds to [accountId], in the direction [signed] gives it. An FX purchase into the account adds the currency bought, and a deposit, withdrawal
     * or deduction moves only the account it is made on.
     */
    fun of(
        accountId: String,
        trn: Trn
    ): BigDecimal {
        val onAccount = trn.asset.id == accountId
        return when {
            boughtInto(accountId, trn) -> trn.quantity.abs()
            !TrnType.isCash(trn.trnType) -> trn.signed(trn.cashAmount)
            onAccount -> trn.signed(trn.quantity)
            else -> BigDecimal.ZERO
        }
    }

    /** Whether [trn] buys the currency of [accountId], so the money lands there. */
    fun boughtInto(
        accountId: String,
        trn: Trn
    ): Boolean = trn.trnType == TrnType.FX_BUY && trn.asset.id == accountId
}