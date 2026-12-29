package com.beancounter.position.performance

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.isReversal
import com.beancounter.common.utils.CashUtils
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.expecting
import com.beancounter.position.accumulation.withSameDayReversalsRated
import java.time.LocalDate

/**
 * One time that an asset was held, from the day of its first entry to the day the last of its units went, if they
 * did. Units that come after that are another holding.
 *
 * @param hadUnits whether any units came yet
 * @param unknown the days on which what it cost turns unknown, and then known again and so on, as only an entry
 *   that puts it in doubt or takes that back can make it
 */
data class HeldTime(
    val from: LocalDate,
    val to: LocalDate? = null,
    val unknown: List<LocalDate> = emptyList(),
    val hadUnits: Boolean = false
) {
    fun isUnknownOn(day: LocalDate): Boolean = unknown.count { it <= day } % 2 == 1
}

/**
 * An asset of a chart.
 *
 * @param asset what names it when the chart leaves it out
 * @param first the day of its first entry
 * @param times each time it was held, oldest first; none for an account in cash
 */
data class ChartedAsset(
    val asset: LeftOut,
    val first: LocalDate,
    val times: List<HeldTime> = emptyList(),
    val isCash: Boolean = false
) {
    val id: String get() = asset.assetId

    /** Whether it is outside every chart, whatever is known of it. */
    val isOutside: Boolean get() = asset.reason == LeftOut.Reason.NOT_MEASURED
}

/** Finds the times the assets of a portfolio were held, as an accumulation of its trns goes through them. */
internal class HeldTimes(
    private val portfolio: Portfolio,
    private val accumulator: Accumulator,
    private val boundary: TwrBoundary
) {
    private val cashUtils = CashUtils()

    fun of(transactions: List<Trn>): List<ChartedAsset> {
        val byDay = transactions.withSameDayReversalsRated().sortedWith(TrnType.inTradeOrder).groupBy { it.tradeDate }
        val soFar = mutableListOf<Trn>()
        var positions = Positions(portfolio)
        var assets = mutableMapOf<String, ChartedAsset>()
        byDay.forEach { (day, dealt) ->
            soFar.addAll(dealt)
            if (dealt.none { it.isReversal }) {
                dealt.forEach { assets.add(it, positions) }
            } else {
                // What it takes back is as if never made, but only from its day on.
                val before = assets
                positions = Positions(portfolio).expecting(soFar)
                assets = mutableMapOf()
                soFar.forEach { assets.add(it, positions) }
                assets.replaceAll { id, asset -> asset.after(before[id], day) }
            }
        }
        return assets.values.toList()
    }

    private fun MutableMap<String, ChartedAsset>.add(
        trn: Trn,
        positions: Positions
    ) {
        val position = accumulator.accumulate(trn, positions)
        listOfNotNull(trn.asset, trn.cashAsset).filter { cashUtils.isCash(it) && !boundary.isExcluded(it) }.forEach {
            putIfAbsent(it.id, ChartedAsset(LeftOut.of(it, LeftOut.Reason.NO_COST), trn.tradeDate, isCash = true))
        }
        if (cashUtils.isCash(trn.asset)) return
        val reason = if (boundary.isExcluded(trn.asset)) LeftOut.Reason.NOT_MEASURED else LeftOut.Reason.NO_COST
        val known = this[trn.asset.id] ?: ChartedAsset(LeftOut.of(trn.asset, reason), trn.tradeDate)
        this[trn.asset.id] = known.copy(times = known.timesAfter(trn, position))
    }

    private fun ChartedAsset.timesAfter(
        trn: Trn,
        position: Position
    ): List<HeldTime> {
        val current = times.lastOrNull()?.takeIf { it.to == null }
        val isHeld = position.quantityValues.hasPosition()
        // What comes in after the last units went belongs to those, and what comes before the first to the first.
        if (current == null && !isHeld && times.isNotEmpty()) return times
        val time = current ?: HeldTime(from = trn.tradeDate)
        val wasHeld = time.hadUnits || isHeld
        val isUnknown =
            if (isHeld) {
                position.getMoneyValues(Position.In.PORTFOLIO, portfolio.currency).costBasis == null
            } else {
                position.endedUnsaid
            }
        val now =
            time.copy(
                to = trn.tradeDate.takeIf { wasHeld && !isHeld },
                hadUnits = wasHeld,
                unknown = time.unknown.ifEmpty { listOfNotNull(trn.tradeDate.takeIf { isUnknown }) }
            )
        return if (current == null) times + now else times.dropLast(1) + now
    }

    /** Whether a balance of nothing ended it, and nothing says what of it was paid out and what was lost. */
    private val Position.endedUnsaid get() = deals.lastOrNull()?.run { isRestated && paid == null } == true

    /** This, found anew on [day], with the days on which it was told otherwise [before] as they were. */
    private fun ChartedAsset.after(
        before: ChartedAsset?,
        day: LocalDate
    ) = copy(
        times =
            times.mapIndexed { index, time ->
                val old =
                    before
                        ?.times
                        ?.getOrNull(index)
                        ?.unknown
                        .orEmpty()
                val isTurned = time.unknown.isNotEmpty() != (old.size % 2 == 1)
                time.copy(unknown = if (isTurned) old + day else old)
            }
    )
}