package com.beancounter.position.accumulation

import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.isReversal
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

private fun pairsTakenBack(trns: Collection<Trn>): Set<Trn> {
    if (trns.none { it.isReversal }) return emptySet()
    val pairs = Collections.newSetFromMap(IdentityHashMap<Trn, Boolean>())
    trns
        .filter { it.trnType.earnsOrCosts }
        .groupBy { Reversible(it.portfolio.id, it.asset.id, it.trnType, it.tradeAmount.abs().stripTrailingZeros()) }
        .values
        .forEach { alike ->
            val (reversals, entries) = alike.sortedBy { it.tradeDate }.partition { it.isReversal }
            entries.zip(reversals).forEach { (entry, reversal) -> pairs.addAll(listOf(entry, reversal)) }
        }
    return pairs
}
