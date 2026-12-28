package com.beancounter.marketdata.cash.ladder

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.cash.CashAutoSettleService.Companion.AUTO_PROVIDER
import java.time.LocalDate

/** The order a cash ladder lists its entries in. */
object LadderOrder {
    private data class SettledTrade(
        val callerId: String,
        val tradeDate: LocalDate
    )

    /**
     * [trns] with each auto-settle leg directly above the trade it settles. Legs are posted again
     * when a trade settles, so a day's legs can come after all of its trades. A leg moves only within
     * its trade's day, so each day closes on the same balance; one whose trade is not here stays put.
     */
    fun withLegsByTrade(trns: List<Trn>): List<Trn> {
        val tradeIds = trns.associate { asTrade(it) to it.id } - null
        val legs = trns.filter { settles(it) in tradeIds }.groupBy { tradeIds[settles(it)] }
        return trns.flatMap { if (settles(it) in tradeIds) emptyList() else legs[it.id].orEmpty() + it }
    }

    private fun isLeg(trn: Trn) = trn.callerRef?.provider == AUTO_PROVIDER

    /**
     * How a leg names [trn], when it is a trade a leg could settle. A trade edited to a `BALANCE`
     * keeps its legs, and a balance comes first in its day, so none goes above it.
     */
    private fun asTrade(trn: Trn): SettledTrade? =
        trn.callerRef
            ?.callerId
            ?.takeIf { it.isNotEmpty() && !isLeg(trn) && trn.trnType != TrnType.BALANCE }
            ?.let { SettledTrade(it, trn.tradeDate) }

    /** The trade [trn] settles that day, when it is a leg. */
    private fun settles(trn: Trn): SettledTrade? =
        trn.callerRef?.takeIf { isLeg(trn) }?.let { SettledTrade(it.batch, trn.tradeDate) }
}