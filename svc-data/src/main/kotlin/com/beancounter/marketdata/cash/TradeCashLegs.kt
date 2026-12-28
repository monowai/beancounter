package com.beancounter.marketdata.cash

import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Finds the auto-settled cash legs that belong to a trade: a WITHDRAWAL and a DEPOSIT.
 *
 * Each leg names its trade in [Trn.settlesTrnId]. Older ones carry only the trade's caller id, which
 * is unique per provider and batch, so that several trades can share it. Such legs are the trade's
 * when no other trade can have them, or when it is the only one whose terms they have.
 */
@Component
class TradeCashLegs(
    private val trnRepository: TrnRepository
) {
    /**
     * The legs of [trade]. [before] is the trade as it was when they were posted: legs without a
     * link are compared with that. Null for a new trade, which has none of its own.
     */
    fun of(
        trade: Trn,
        before: Trn? = trade
    ): CashLegs {
        val linked = trnRepository.findBySettlesTrnId(trade.id)
        return if (linked.isEmpty()) unlinked(trade, before) else CashLegs(linked)
    }

    private fun unlinked(
        trade: Trn,
        before: Trn?
    ): CashLegs {
        val callerId = trade.callerRef?.callerId ?: return CashLegs()
        val legs =
            trnRepository
                .findByCallerRefProviderAndCallerRefBatch(CallerRef.AUTO_SETTLE, callerId)
                .filter { it.settlesTrnId == null }
        if (legs.isEmpty()) return CashLegs()
        // A trade that has its own legs has no claim on these.
        val rivals =
            trnRepository
                .findByTradeCallerId(callerId)
                .filter { it.id != trade.id && !trnRepository.existsBySettlesTrnId(it.id) }
        val owner = trade.portfolio.owner.id
        val owned = legs.filter { it.portfolio.owner.id == owner }
        val ownRivals = rivals.filter { it.portfolio.owner.id == owner }
        return when {
            owned.isEmpty() -> CashLegs()
            rivals.isEmpty() -> CashLegs(legs)
            ownRivals.isNotEmpty() -> fitting(trade, before, ownRivals, owned)
            isPair(owned) -> CashLegs(owned)
            else -> doubtful(trade)
        }
    }

    /** The pair among [legs] that has [before]'s terms and no rival's. In doubt when a pair could be of more than one trade. */
    private fun fitting(
        trade: Trn,
        before: Trn?,
        rivals: List<Trn>,
        legs: List<Trn>
    ): CashLegs {
        val claims =
            legs.groupBy(::LegTerms).values.map { pair ->
                pair to (rivals + listOfNotNull(before)).filter { isPair(pair) && fits(pair, it) }
            }
        val own = claims.filter { (_, trades) -> before != null && trades.singleOrNull() === before }
        return when {
            own.size == 1 -> CashLegs(own.single().first)
            before == null || claims.all { (_, trades) -> trades.size == 1 && own.isEmpty() } -> CashLegs()
            else -> doubtful(trade)
        }
    }

    private fun isPair(legs: List<Trn>): Boolean =
        legs.map { it.trnType }.sorted() == listOf(TrnType.DEPOSIT, TrnType.WITHDRAWAL)

    /** Whether [pair] moved [trade]'s cash. A trade can have moved, so its portfolio only rules a pair out by side. */
    private fun fits(
        pair: List<Trn>,
        trade: Trn
    ): Boolean {
        val ownSide = if (trade.trnType in CashAutoSettleService.cashDebitTypes) TrnType.DEPOSIT else TrnType.WITHDRAWAL
        return pair.all {
            it.asset.id == trade.cashAsset?.id &&
                it.tradeAmount.abs().compareTo(trade.cashAmount.abs()) == 0 &&
                it.status == trade.status &&
                it.tradeDate in listOf(trade.tradeDate, trade.settleDate) &&
                (it.portfolio.id != trade.portfolio.id || it.trnType == ownSide)
        }
    }

    private fun doubtful(trade: Trn) =
        CashLegs(
            warnings =
                listOf(
                    "Trade ${trade.id} (${trade.trnType} ${trade.asset.code}) may already have cash legs, but they " +
                        "could be another trade's; no cash was changed. Check its cash by hand"
                )
        )

    /** What the two legs of one pair have in common. */
    private data class LegTerms(
        val cashAssetId: String,
        val amount: BigDecimal,
        val tradeDate: LocalDate
    ) {
        constructor(leg: Trn) : this(leg.asset.id, leg.tradeAmount.abs().stripTrailingZeros(), leg.tradeDate)
    }
}

/** A trade's [legs], or [warnings] in place of legs that could be its own or another trade's. */
data class CashLegs(
    val legs: List<Trn> = emptyList(),
    val warnings: List<String> = emptyList()
)
