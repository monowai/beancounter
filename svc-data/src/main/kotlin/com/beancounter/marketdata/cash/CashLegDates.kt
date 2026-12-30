package com.beancounter.marketdata.cash

import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.model.Trn
import com.beancounter.marketdata.trn.TrnRepository
import java.time.LocalDate

/**
 * The day each cash leg of a trade moves its cash. A trade moves cash on its trade date, so both
 * legs do too. The exception is a funding account whose balance the owner set from the trade date on
 * and before the trade settled. That balance still held the money, and replaces everything before
 * it, so there the cash moves on the settle date.
 *
 * The trade's own side stays on the trade date when a balance was set between the two in its
 * portfolio as well: that one replaces the trade's cash, so it has to replace what was sent for it.
 */
class CashLegDates(
    private val trnRepository: TrnRepository,
    private val fxTransactions: FxTransactions
) {
    /** The days for [trade], which settles on [settleDate], between the portfolios [ownId] and [fundingId]. */
    fun of(
        trade: Trn,
        settleDate: LocalDate?,
        cashAssetId: String,
        ownId: String,
        fundingId: String
    ): LegDays {
        val traded = trade.tradeDate

        fun balanceSet(portfolioId: String) =
            settleDate != null && trnRepository.isBalanceSet(portfolioId, cashAssetId, traded, settleDate)

        if (settleDate == null || !balanceSet(fundingId)) return LegDays(traded, traded)
        return LegDays(own = if (balanceSet(ownId)) traded else settleDate, funding = settleDate)
    }

    /**
     * Puts the legs already posted on the days they have now that [balance] is recorded, at the rates
     * of those days: that is what an account the money is in is worth then. Only those
     * of trades it falls between the trade date and the settle date of can change.
     *
     * An older pair can have a half in another owner's portfolio. A balance never changes an entry
     * in a portfolio of another owner, so that half keeps its day; each account still ends up right.
     */
    fun follow(balance: Trn): AutoSettleResult {
        val trades =
            trnRepository.findTradesSettlingAcross(balance.portfolio.id, balance.asset.id, balance.tradeDate)
        val moved = trades.flatMap(::moved).filter { (leg, _) -> sameOwner(leg, balance) }
        val replaced = moved.map { (leg, _) -> leg.copy() }
        val saved = moved.map { (leg, day) -> leg.apply { tradeDate = day }.also(fxTransactions::renewRates) }
        if (saved.isNotEmpty()) trnRepository.saveAll(saved)
        return AutoSettleResult(transactions = saved, replaced = replaced)
    }

    /** The legs of [trade] that are not on their day, each with that day. */
    private fun moved(trade: Trn): List<Pair<Trn, LocalDate>> {
        val pair = trnRepository.findBySettlesTrnId(trade.id)
        val own = pair.singleOrNull { it.trnType == ownSide(trade) }
        val funding = pair.singleOrNull { it.trnType != ownSide(trade) }
        if (own == null || funding == null) return emptyList()
        val days = of(trade, funding.settleDate, funding.asset.id, own.portfolio.id, funding.portfolio.id)
        return listOf(own to days.own, funding to days.funding).filter { (leg, day) -> leg.tradeDate != day }
    }
}

/** The day cash moves in the trade's [own] portfolio, and in the [funding] one. */
data class LegDays(
    val own: LocalDate,
    val funding: LocalDate
)