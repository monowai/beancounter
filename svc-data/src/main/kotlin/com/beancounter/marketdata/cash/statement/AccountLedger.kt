package com.beancounter.marketdata.cash.statement

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What an account holds after its transactions, as svc-position accumulates it: the last `BALANCE` replaces
 * everything up to the end of its day, and what is dated after it adds to it.
 */
internal class AccountLedger(
    accountId: String,
    trns: Collection<Trn>
) {
    /** The last balance set on the account itself: one set on another asset can still name this account as its cash. */
    private val set: Trn? =
        trns
            .filter { it.trnType == TrnType.BALANCE && it.asset.id == accountId }
            .maxWithOrNull(compareBy({ it.tradeDate }, { it.createdAt }))

    val balance: BigDecimal =
        (set?.tradeAmount ?: BigDecimal.ZERO) +
            trns
                .filter { it.trnType != TrnType.BALANCE && moves(it.tradeDate) }
                .sumOf { AccountEntry.moved(accountId, it) }

    /** Whether money dated [date] adds to the balance: up to the day one was set, it is already in it. */
    fun moves(date: LocalDate): Boolean = set == null || date > set.tradeDate
}