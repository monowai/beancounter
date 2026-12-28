package com.beancounter.marketdata.cash.ladder

import com.beancounter.common.contracts.TrnPayload
import java.math.BigDecimal

/** What an entry did to the account's cash, and what the account then held, in its currency. */
data class LadderBalance(
    val cash: BigDecimal,
    val balance: BigDecimal
)

/** A cash account's transactions, newest first, with the [balances] of each by its id. */
data class CashLadderResponse(
    val data: TrnPayload,
    val balances: Map<String, LadderBalance>
) {
    constructor(entries: List<LedgerEntry>) : this(
        TrnPayload.from(entries.map { it.trn }),
        entries.associate { it.trn.id to LadderBalance(it.cash, it.balance) }
    )
}