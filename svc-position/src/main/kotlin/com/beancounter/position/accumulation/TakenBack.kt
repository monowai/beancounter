package com.beancounter.position.accumulation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.isReversal
import com.beancounter.common.model.rateFor
import java.math.BigDecimal
import java.util.Collections
import java.util.IdentityHashMap

/** Tells these positions which of [trns], that are to accumulate, a later one takes back, and which do so. */
fun Positions.expecting(trns: Collection<Trn>): Positions = apply { takenBack = pairsTakenBack(trns) }

/** What an entry and its reversal have in common. */
private data class Reversible(
    val portfolioId: String,
    val assetId: String,
    val type: TrnType,
    val amount: BigDecimal
)

private fun pairsTakenBack(trns: Collection<Trn>): Set<Trn> =
    if (trns.none { it.isReversal }) emptySet() else bothOf(pairsOf(trns))

/** The entries that another of the same day takes back, and those that do so: no money was ever moved by them. */
fun Collection<Trn>.takenBackSameDay(): Set<Trn> =
    if (none { it.isReversal }) emptySet() else bothOf(groupBy { it.tradeDate }.values.flatMap(::pairsOf))

private fun bothOf(pairs: List<Pair<Trn, Trn>>): Set<Trn> =
    Collections.newSetFromMap(IdentityHashMap<Trn, Boolean>()).apply {
        pairs.forEach { (entry, reversal) -> addAll(listOf(entry, reversal)) }
    }

/** Each income or cost in [trns] that is taken back, with what does so. */
private fun pairsOf(trns: Collection<Trn>): List<Pair<Trn, Trn>> =
    trns
        .filter { it.trnType.earnsOrCosts }
        .groupBy { Reversible(it.portfolio.id, it.asset.id, it.trnType, it.tradeAmount.abs().stripTrailingZeros()) }
        .values
        .flatMap { alike ->
            val (reversals, entries) = alike.sortedBy { it.tradeDate }.partition { it.isReversal }
            entries.zip(reversals)
        }

/**
 * These entries with any rate for an income or a cost that is taken back the same day, where one of the two has
 * none: what they come to together is nothing in every currency. An amount that is wanting would be unknown for good.
 */
fun Collection<Trn>.withSameDayReversalsRated(): List<Trn> {
    if (none { it.isReversal }) return toList()
    val rated = IdentityHashMap<Trn, Trn>()
    groupBy { it.tradeDate to it.tradeCurrency.code }
        .values
        .flatMap(::pairsOf)
        .filter { (entry, reversal) -> !entry.isRated || !reversal.isRated }
        .forEach { pair -> pair.toList().forEach { rated[it] = it.atPar() } }
    return map { rated[it] ?: it }
}

private val Trn.isRated get() = rateFor(Position.In.BASE) != null && rateFor(Position.In.PORTFOLIO) != null

private fun Trn.atPar() =
    copy(tradePortfolioRate = BigDecimal.ONE, tradeBaseRate = BigDecimal.ONE, tradeHoldingRate = BigDecimal.ONE)