package com.beancounter.marketdata.cash.ladder

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.statedBalance
import java.math.BigDecimal
import java.time.LocalDate

/** An entry of an account, the [cash] it moved, and the [balance] the account then held. */
data class LedgerEntry(
    val trn: Trn,
    val cash: BigDecimal,
    val balance: BigDecimal
)

/**
 * What an account holds after each of its transactions, as svc-position accumulates it: a `BALANCE`
 * replaces everything up to the end of its day, and what is dated after it adds to it.
 *
 * [trns] come newest first with a `BALANCE` first in its day, as the cash ladder query returns them.
 */
class AccountLedger(
    private val accountId: String,
    trns: List<Trn>
) {
    /** In the order of the transactions given. The cash of a `BALANCE` is the change that setting it made. */
    val entries: List<LedgerEntry> = accumulate(trns)

    val balance: BigDecimal = entries.firstOrNull()?.balance ?: BigDecimal.ZERO

    private val setOn: LocalDate? = trns.firstOrNull(::sets)?.tradeDate

    /** Whether money dated [date] adds to the balance: up to the day one was set, it is already in it. */
    fun moves(date: LocalDate): Boolean = setOn == null || date > setOn

    private fun accumulate(trns: List<Trn>): List<LedgerEntry> {
        var held = BigDecimal.ZERO
        return trns
            .asReversed()
            .map { trn ->
                val cash = if (sets(trn)) trn.statedBalance - held else CashMovement.of(accountId, trn)
                held += cash
                LedgerEntry(trn, cash, held)
            }.asReversed()
    }

    /** A balance set on another asset can still name this account as its cash. */
    private fun sets(trn: Trn): Boolean = trn.trnType == TrnType.BALANCE && trn.asset.id == accountId
}