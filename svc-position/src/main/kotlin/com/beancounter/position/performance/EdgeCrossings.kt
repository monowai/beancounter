package com.beancounter.position.performance

import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Crossing
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.rateFor
import com.beancounter.common.model.recordCrossing
import com.beancounter.common.utils.CashUtils
import com.beancounter.position.accumulation.AccumulationOrder
import com.beancounter.position.accumulation.Accumulator
import java.math.BigDecimal

/**
 * What crosses the edge of a portfolio: the one definition behind the money moved on a day, the change of that
 * day and the contributions of growth. [boundary] says which assets are inside; every one of them unless told.
 * [rates] are the market's; without them money counts at the rate its trn states.
 *
 * - Money that enters or leaves by itself does; see [TwrBoundary.isExternalCashFlow].
 * - A trade, dividend, income or cost with no cash asset settles outside: a buy or a cost is paid from there and
 *   sale proceeds, a dividend or income leave at once. The trade amount moves, so a realised gain stays in the
 *   return when its proceeds go.
 * - A balance that is stated changes what is there. On cash all of the change moved. Of any other account what
 *   moved is what [com.beancounter.position.accumulation.BalanceBehaviour] takes as paid in, and the rest is
 *   return.
 * - ADD and REDUCE move units without money. They are worth what the market says that day, so moving them is
 *   neither return nor loss. The trn's own price is often the original cost carried over and is not used.
 * - The cash leg of a trade in an asset that is outside moves money between cash inside and that asset.
 *
 * Anything else stays inside, such as what a holding or an account earned or cost there.
 */
class EdgeCrossings(
    private val accumulator: Accumulator,
    private val boundary: TwrBoundary = TwrBoundary.EVERYTHING,
    private val rates: DayRates = DayRates.STATED
) {
    private val cashUtils = CashUtils()

    /** Accumulates [step], and keeps on [positions] what it moved across the edge. */
    fun record(
        step: AccumulationOrder.Step,
        positions: Positions
    ) {
        when (step.leg) {
            AccumulationOrder.Leg.ALL -> accumulate(step.trn, positions)
            AccumulationOrder.Leg.HOLDING -> accumulate(step.trn, positions, accumulator::accumulateHolding)
            AccumulationOrder.Leg.CASH -> null.also { accumulator.settle(step.trn, positions) }
        }?.let(positions::recordCrossing)
    }

    /** Accumulates [trn] and returns what it moved across the edge, if anything. */
    fun accumulate(
        trn: Trn,
        positions: Positions,
        by: (Trn, Positions) -> Position = accumulator::accumulate
    ): Crossing? {
        val held = positions.unitsOf(trn.asset)
        by(trn, positions)
        return when {
            boundary.isExternalCashFlow(trn) || boundary.isSettledOutside(trn) -> {
                val money = trn.convert(trn.moneyMoved, positions.portfolio, rates)
                Crossing(trn.asset, trn.tradeDate, money, trn.isMoneyIn, funds = trn.funds)
            }
            boundary.isExcludedCashLeg(trn) -> {
                val money = trn.convert(trn.cashLeg, positions.portfolio, rates)
                Crossing(trn.asset, trn.tradeDate, money, TrnType.isCashCredited(trn.trnType))
            }
            boundary.isInKindTransfer(trn) -> {
                val units = positions.unitsOf(trn.asset) - held
                val isInItsCurrency = trn.tradeCurrency.code == Positions.holdingCurrency(trn).code
                val stated = if (isInItsCurrency) trn.rateFor(Position.In.PORTFOLIO) else null
                Crossing(trn.asset, trn.tradeDate, null, units.signum() > 0, units = units, statedRate = stated)
            }
            boundary.restatesBalance(trn) -> {
                stated(trn, positions, positions.unitsOf(trn.asset) - held)
            }
            else -> {
                null
            }
        }?.takeUnless { it.units?.signum() == 0 }
    }

    private fun stated(
        trn: Trn,
        positions: Positions,
        change: BigDecimal
    ): Crossing? {
        if (change.signum() == 0) return null
        val position = positions.getOrThrow(trn.asset)
        val paidIn = if (cashUtils.isCash(trn.asset)) change else position.deals.lastOrNull()?.paid
        return Crossing(
            trn.asset,
            trn.tradeDate,
            money = trn.convert(Moved(paidIn, trn.tradeCurrency), positions.portfolio, rates),
            isIn = change.signum() > 0,
            isUnsaid = paidIn == null
        )
    }
}

/** The trade in another portfolio that this entry pays or is paid for. Null on any other entry. */
internal val Trn.funds: String? get() = callerRef?.takeIf { it.provider == CallerRef.AUTO_SETTLE }?.batch

/** The trades that more than one of these portfolios moved money for: none of it came or went for them together. */
internal fun List<Set<String>>.settledBetweenThem(): Set<String> =
    flatten()
        .groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys