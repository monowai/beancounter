package com.beancounter.position.performance

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.performance.cache.CachedSnapshot
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Replays a portfolio's trns in date order and values it on each valuation date,
 * recording the flows that cross the [TwrBoundary] on the way.
 */
@Component
class SnapshotReplayer(
    private val accumulator: Accumulator,
    private val boundary: TwrBoundary
) {
    private val cashUtils = CashUtils()

    /**
     * The holdings growth leaves out, as what they cost in [portfolio]'s currency is not known. It needs every
     * trn: one that comes late in the series leaves its holding out of all of it.
     */
    fun withoutCost(
        portfolio: Portfolio,
        transactions: List<Trn>
    ): List<LeftOut> {
        val positions = Positions(portfolio)
        transactions.sortedWith(TrnType.inTradeOrder).forEach { accumulator.accumulate(it, positions) }
        return positions.positions.values
            .filterNot { cashUtils.isCash(it.asset) || boundary.isExcluded(it.asset) }
            .filterNot { it.getMoneyValues(Position.In.PORTFOLIO, portfolio.currency).isCostKnown() }
            .map { LeftOut.of(it.asset, LeftOut.Reason.NO_COST) }
    }

    /** The assets of [transactions] that growth can measure, but for cash. */
    fun assetIds(transactions: List<Trn>): Set<String> =
        transactions
            .map { it.asset }
            .filterNot { cashUtils.isCash(it) || boundary.isExcluded(it) }
            .map { it.id }
            .toSet()

    /**
     * When to value the portfolio: at each flow event plus the first of each month,
     * and always [startDate] and [endDate], all within the range.
     */
    fun valuationDates(
        transactions: List<Trn>,
        startDate: LocalDate,
        endDate: LocalDate,
        leftOut: List<LeftOut> = emptyList()
    ): List<LocalDate> {
        val measured = boundary.leavingOut(leftOut)
        val cashFlowDates =
            transactions
                .filter { measured.isFlowEvent(it) }
                .filter { !it.tradeDate.isBefore(startDate) && !it.tradeDate.isAfter(endDate) }
                .map { it.tradeDate }

        return (cashFlowDates + monthlyDates(startDate, endDate) + listOf(startDate, endDate))
            .filter { !it.isBefore(startDate) && !it.isAfter(endDate) }
            .distinct()
            .sorted()
    }

    /** One snapshot per date in [valuationDates], each in [portfolio]'s currency, its growth without [leftOut]. */
    fun replay(
        portfolio: Portfolio,
        transactions: List<Trn>,
        valuationDates: List<LocalDate>,
        prices: HistoricalPrices,
        leftOut: List<LeftOut> = emptyList()
    ): List<CachedSnapshot> {
        val measured = boundary.leavingOut(leftOut)
        val inOrder = transactions.sortedWith(TrnType.inTradeOrder)
        val replay = SnapshotReplay(portfolio, inOrder, prices, accumulator, measured)
        return valuationDates.map { date ->
            val snapshot = replay.snapshotOn(date)
            if (leftOut.isEmpty()) snapshot else snapshot.copy(leftOut = leftOut)
        }
    }

    /** The first of each month after [startDate], up to [endDate]. */
    private fun monthlyDates(
        startDate: LocalDate,
        endDate: LocalDate
    ): List<LocalDate> {
        val dates = mutableListOf<LocalDate>()
        var current = startDate.withDayOfMonth(1).plusMonths(1)
        while (!current.isAfter(endDate)) {
            dates.add(current)
            current = current.plusMonths(1)
        }
        return dates
    }
}

/**
 * One pass over a portfolio's trns. Positions and running totals advance with each
 * [snapshotOn] call, so dates must be asked for in order.
 */
private class SnapshotReplay(
    private val portfolio: Portfolio,
    private val transactions: List<Trn>,
    private val prices: HistoricalPrices,
    private val accumulator: Accumulator,
    private val boundary: TwrBoundary
) {
    private val positions = Positions(portfolio)
    private var trnIndex = 0

    /** What was paid in so far. Null from the first flow whose amount is not known. */
    private var netContributions: BigDecimal? = BigDecimal.ZERO
    private var flowOnDay: BigDecimal? = BigDecimal.ZERO
    private var cumulativeDividends: BigDecimal? = BigDecimal.ZERO

    /**
     * What the BALANCE trns of the day being valued added beyond their contributions: earned before the
     * day's money came in, not by it. Null when it needs a price that is not known.
     */
    private var restatedReturn: BigDecimal? = BigDecimal.ZERO

    /** Whether anything measured was below nothing since the snapshot before the one being taken. */
    private var owes = false

    fun snapshotOn(valDate: LocalDate): CachedSnapshot {
        owes = boundary.held(positions).any { boundary.owes(positions, it.asset) }
        advanceWhile { it.tradeDate.isBefore(valDate) || (it.tradeDate == valDate && it.trnType == TrnType.SPLIT) }
        // Any entry can be on the day of another portfolio's flow, and what it gained or cost is after that.
        val valueBeforeFlow = if (remaining.firstOrNull()?.tradeDate == valDate) growthValueOn(valDate) else null
        restatedReturn = BigDecimal.ZERO
        flowOnDay = BigDecimal.ZERO
        advanceWhile { it.tradeDate == valDate }
        val marketValue = prices.on(valDate).marketValue(positions, portfolio.currency)
        val measuredValue = prices.on(valDate).marketValue(positions, portfolio.currency, boundary)
        return CachedSnapshot(
            valuationDate = valDate,
            marketValue = marketValue,
            externalCashFlow = flowOnDay,
            netContributions = netContributions,
            cumulativeDividends = cumulativeDividends,
            holdsUnits = boundary.held(positions).isNotEmpty(),
            valueBeforeFlow = valueBeforeFlow plusKnown restatedReturn,
            growthValue = measuredValue ?: growthValueOn(valDate),
            measuredValue = measuredValue,
            owes = owes
        )
    }

    private fun growthValueOn(valDate: LocalDate) =
        prices.on(valDate).growthValue(positions, portfolio.currency, boundary)

    private val remaining get() = transactions.subList(trnIndex, transactions.size)

    /**
     * Accumulates the next trns for as long as they are [due], folding contributions and
     * dividends onto the running totals.
     */
    private fun advanceWhile(due: (Trn) -> Boolean) {
        while (trnIndex < transactions.size && due(transactions[trnIndex])) {
            val trn = transactions[trnIndex]
            val amount = accumulateFlow(trn)
            owes = owes || listOfNotNull(trn.asset, trn.cashAsset).any { boundary.owes(positions, it) }
            netContributions = netContributions plusKnown amount
            flowOnDay = flowOnDay plusKnown amount
            // What an asset growth leaves out pays is money in from outside.
            val isEarned = !boundary.isExcluded(trn.asset) && !boundary.isExternalCashFlow(trn)
            if (trn.trnType in earnings && isEarned) {
                cumulativeDividends = cumulativeDividends plusKnown trn.signedAmountIn(portfolio)
            }
            trnIndex++
        }
    }

    /**
     * Accumulates [trn] and returns the external flow it carries across the TWR
     * boundary, in portfolio currency: zero when it carries none, null when what it carries is not known.
     *
     * - Money that enters or leaves by itself is a flow; see [TwrBoundary.isExternalCashFlow].
     * - A BALANCE on an included asset restates the balance. The rise in its basis is
     *   fresh principal, so it is a flow. For a non-cash asset that basis is what
     *   [com.beancounter.position.accumulation.BalanceBehaviour] takes as paid in. What is left over is return.
     * - The cash leg of a trade in an excluded asset moves money between cash
     *   inside TWR and an asset outside it, so it is a flow too.
     * - ADD and REDUCE move units in or out without cash (an in-specie transfer). The
     *   flow is the units' market value on the trade date, or the cost they are carried at
     *   when there is no price, so the transfer itself is neither return nor loss. The trn's own
     *   price is often the original cost carried over and is not used.
     * - A trade, dividend, income or cost with no cash asset settles outside the portfolio: a buy
     *   or a cost is funded from outside and sale proceeds, a dividend or income leave at once. The trade
     *   amount is the flow, so a realised gain stays in the return when its proceeds go.
     */
    private fun accumulateFlow(trn: Trn): BigDecimal? {
        val before = if (boundary.restatesBalance(trn)) balanceState(trn) else null
        val inKindBefore = inKindState(trn)
        accumulator.accumulate(trn, positions)
        return when {
            boundary.isExternalCashFlow(trn) || boundary.isSettledOutside(trn) -> trn.moneyMovedIn(portfolio)
            before != null -> balanceFlow(trn, before)
            boundary.isExcludedCashLeg(trn) -> trn.cashLegIn(portfolio)
            inKindBefore != null -> inKindValue(trn, inKindBefore)
            else -> BigDecimal.ZERO
        }
    }

    /**
     * What the holding [trn] is in is worth on its trade date, in portfolio currency. Null when it holds
     * something and there is no price or rate.
     */
    private fun holdingValue(trn: Trn): BigDecimal? {
        val position = positions.getOrCreate(trn)
        val units = position.quantityValues.getTotal()
        return if (units.signum() == 0) {
            BigDecimal.ZERO
        } else {
            prices.on(trn.tradeDate).unitValue(position, portfolio.currency)?.multiply(units)
        }
    }

    /** The contribution a BALANCE states. The rest of the rise in the holding's value goes to [restatedReturn]. */
    private fun balanceFlow(
        trn: Trn,
        before: BalanceState
    ): BigDecimal? {
        val after = balanceState(trn)
        val flow = after.basis minusKnown before.basis
        restatedReturn = restatedReturn plusKnown (after.value minusKnown before.value minusKnown flow)
        return flow
    }

    private fun balanceState(trn: Trn) = BalanceState(boundary.balanceBasis(trn, positions), holdingValue(trn))

    /** The position as an in-specie ADD or REDUCE of an included asset finds it; null for any other trn. */
    private fun inKindState(trn: Trn): InKindState? {
        if (!boundary.isInKindTransfer(trn)) return null
        val position = positions.getOrCreate(trn)
        return InKindState(
            position.quantityValues.getTotal(),
            prices.on(trn.tradeDate).transferValue(position, portfolio.currency)
        )
    }

    /**
     * Market value, in portfolio currency, of the units an in-specie trn moved. An asset
     * with no market price is carried at average cost, which a first ADD only sets and
     * a REDUCE to zero clears, so the value is read after the trn and, failing that,
     * [before] it. With neither a price nor a cost basis, the trn's own amount is the
     * value moved; only when that is zero too, or no units moved, is the flow left out.
     */
    private fun inKindValue(
        trn: Trn,
        before: InKindState
    ): BigDecimal? {
        val after = inKindState(trn) ?: return null
        val unitsMoved = after.units.subtract(before.units)
        val unitValue = after.unitValue ?: before.unitValue
        return when {
            unitValue != null -> unitsMoved.multiply(unitValue)
            unitsMoved.signum() == 0 -> BigDecimal.ZERO
            else -> tradeAmountFlow(trn, unitsMoved)
        }
    }

    /** [trn]'s own amount in portfolio currency, signed by [unitsMoved]. */
    private fun tradeAmountFlow(
        trn: Trn,
        unitsMoved: BigDecimal
    ): BigDecimal? {
        val tradeAmount = trn.tradeAmountIn(portfolio)
        if (tradeAmount?.signum() == 0) {
            log.warn(
                "No price, cost basis or amount for in-specie {} of {} on {}; left out of TWR flows",
                trn.trnType,
                trn.asset.code,
                trn.tradeDate
            )
        }
        return if (unitsMoved.signum() < 0) tradeAmount?.negate() else tradeAmount
    }

    /** What a restated holding cost and is worth on the trn's date, in portfolio currency; each null when not known. */
    private class BalanceState(
        val basis: BigDecimal?,
        val value: BigDecimal?
    )

    /** A position's units and per-unit value on a trn's trade date, in portfolio currency. */
    private class InKindState(
        val units: BigDecimal,
        val unitValue: BigDecimal?
    )

    companion object {
        private val log = LoggerFactory.getLogger(SnapshotReplayer::class.java)
        private val earnings = setOf(TrnType.DIVI, TrnType.INCOME)
    }
}