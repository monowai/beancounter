package com.beancounter.marketdata.cash

import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.takesCash
import com.beancounter.marketdata.portfolio.FundingPortfolios
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Finds the auto-settled cash legs that belong to a trade: a WITHDRAWAL and a DEPOSIT.
 *
 * Each leg names its trade in [Trn.settlesTrnId]. Older ones carry only the trade's caller id, which
 * is unique per provider and batch, so that several trades can share it. Such legs are the trade's
 * when no other trade can have them, or when it is the only one whose terms they have. Another
 * owner's leg is one only when it is certainly the other half of the trade's single leg.
 */
@Component
class TradeCashLegs(
    private val trnRepository: TrnRepository,
    private val fundingPortfolios: FundingPortfolios
) {
    /**
     * The legs of [trade], which was there before this write. [before] is the trade as it was when
     * they were posted: legs without a link are compared with that. A new trade has none of its
     * own; see [leftBehind].
     */
    fun of(
        trade: Trn,
        before: Trn = trade
    ): CashLegs {
        val linked = trnRepository.findBySettlesTrnId(trade.id)
        return if (linked.isEmpty()) unlinked(trade, before) else CashLegs(linked)
    }

    /**
     * What the owner of [trade], a new one, should know of older cash legs of theirs with its caller
     * id that no trade is left to have. They are not its own, so they stay as they are.
     */
    fun leftBehind(trade: Trn): List<String> {
        val callerId = trade.callerRef?.callerId ?: return emptyList()
        val owned = withoutTrade(callerId).filter { sameOwner(it, trade) }
        if (owned.isEmpty() || rivals(trade, callerId).any { sameOwner(it, trade) }) return emptyList()
        return listOf(
            "Older cash legs with the reference of trade ${trade.id} (${trade.trnType} ${trade.asset.code}) " +
                "have no trade; they were kept. Check that cash by hand"
        )
    }

    /**
     * What to tell of legs that stayed when [trade], [before] until now, was saved as one that posts
     * none: they still hold the cash of [before]. Only for a caller who may change them.
     */
    fun notMoved(
        trade: Trn,
        before: Trn
    ): List<String> {
        val legs = of(trade, before).legs
        if (legs.isEmpty()) return emptyList()
        val named =
            legs.joinToString { leg ->
                val amount = leg.tradeAmount.abs().toPlainString()
                "${leg.trnType} $amount ${leg.tradeCurrency.code} in ${leg.portfolio.code} (${leg.id})"
            }
        return listOf(
            "Trade ${trade.id} (${trade.trnType} ${trade.asset.code}) posts no cash now, but the entries " +
                "posted for it before are still there: $named. Check that cash by hand"
        )
    }

    private fun withoutTrade(callerId: String): List<Trn> =
        trnRepository
            .findByCallerRefProviderAndCallerRefBatch(CallerRef.AUTO_SETTLE, callerId)
            .filter { it.settlesTrnId == null }

    /** The other trades with [callerId]. One that has its own legs has no claim on any without a trade. */
    private fun rivals(
        trade: Trn,
        callerId: String
    ): List<Trn> =
        trnRepository
            .findByTradeCallerId(callerId)
            .filter { it.id != trade.id && !trnRepository.existsBySettlesTrnId(it.id) }

    private fun unlinked(
        trade: Trn,
        before: Trn
    ): CashLegs {
        val callerId = trade.callerRef?.callerId ?: return CashLegs()
        val legs = withoutTrade(callerId)
        if (legs.isEmpty()) return CashLegs()
        val rivals = rivals(trade, callerId)
        val owned = legs.filter { sameOwner(it, trade) }
        val ownRivals = rivals.filter { sameOwner(it, trade) }
        return when {
            owned.isEmpty() -> {
                CashLegs()
            }
            rivals.isEmpty() && (owned.size > 1 || legs.size == 1 || isSharedPair(legs, trade)) -> {
                CashLegs(if (owned.size > 1) owned else legs)
            }
            ownRivals.isNotEmpty() -> {
                fitting(trade, before, ownRivals, owned)
            }
            isPair(owned) -> {
                CashLegs(owned)
            }
            else -> {
                doubtful(trade)
            }
        }
    }

    /**
     * The pair among [legs] that has [before]'s terms and no rival's. In doubt when a pair could be
     * of more than one trade.
     */
    private fun fitting(
        trade: Trn,
        before: Trn,
        rivals: List<Trn>,
        legs: List<Trn>
    ): CashLegs {
        val claims =
            legs.groupBy(::LegTerms).values.map { pair ->
                pair to (rivals + before).filter { isPair(pair) && fits(pair, it) }
            }
        val own = claims.filter { (_, trades) -> trades.singleOrNull() === before }
        return when {
            own.size == 1 -> CashLegs(own.single().first)
            claims.all { (_, trades) -> trades.size == 1 && own.isEmpty() } -> CashLegs()
            else -> doubtful(trade)
        }
    }

    /** Whether [legs] are one pair with a half in another owner's portfolio that can fund [trade]. */
    private fun isSharedPair(
        legs: List<Trn>,
        trade: Trn
    ): Boolean =
        isPair(legs) &&
            legs.distinctBy(::LegTerms).size == 1 &&
            legs.all { fundingPortfolios.find(it.portfolio.id, trade.portfolio.owner) != null }

    /** Whether [pair] moved [trade]'s cash. A trade can have moved, so its portfolio only rules a pair out by side. */
    private fun fits(
        pair: List<Trn>,
        trade: Trn
    ): Boolean {
        val ownSide = ownSide(trade)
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

private fun isPair(legs: List<Trn>): Boolean =
    legs.map { it.trnType }.sorted() == listOf(TrnType.DEPOSIT, TrnType.WITHDRAWAL)

/** The leg of [trade]'s pair that is in the trade's own portfolio; the other is in the funding one. */
private fun ownSide(trade: Trn): TrnType = if (trade.takesCash) TrnType.DEPOSIT else TrnType.WITHDRAWAL

/**
 * Whether these are entries auto-settle posted for [trade], and that say so, while it was in the
 * portfolio it is in now.
 */
internal fun List<Trn>.arePostedFor(trade: Trn): Boolean =
    all { it.callerRef?.provider == CallerRef.AUTO_SETTLE && it.settlesTrnId == trade.id } &&
        any { it.portfolio.id == trade.portfolio.id && it.trnType == ownSide(trade) }

internal fun sameOwner(
    one: Trn,
    other: Trn
) = one.portfolio.owner.id == other.portfolio.owner.id

/** A trade's [legs], or [warnings] in place of legs that could be its own or another trade's. */
data class CashLegs(
    val legs: List<Trn> = emptyList(),
    val warnings: List<String> = emptyList()
)