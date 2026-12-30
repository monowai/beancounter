package com.beancounter.position.performance

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.model.Asset
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.merged
import com.beancounter.common.model.statedBalance
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.expecting
import com.beancounter.position.accumulation.takenBackSameDay
import com.beancounter.position.accumulation.withSameDayReversalsRated
import com.beancounter.position.performance.cache.CachedSnapshot
import com.beancounter.position.performance.cache.Omitted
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
    /** The assets of [transactions], with the times they were held; see [HeldTimes]. */
    fun assets(
        portfolio: Portfolio,
        transactions: List<Trn>
    ): List<ChartedAsset> = HeldTimes(portfolio, accumulator, boundary).of(transactions)

    /** What earned something at a rate into [portfolio]'s currency that is not known. */
    fun withoutIncomeRate(
        portfolio: Portfolio,
        transactions: List<Trn>
    ): List<LeftOut> =
        transactions
            .withSameDayReversalsRated()
            .filter { boundary.isEarned(it) && it.signedAmountIn(portfolio) == null }
            .map { LeftOut.of(it.asset, LeftOut.Reason.NO_COST) }
            .merged()

    /**
     * When to value the portfolio: at each flow event plus the first of each month,
     * and always [startDate] and [endDate], all within the range.
     */
    fun valuationDates(
        transactions: List<Trn>,
        startDate: LocalDate,
        endDate: LocalDate,
        leftOut: List<LeftOutTime> = emptyList()
    ): List<LocalDate> {
        val cashFlowDates =
            transactions
                .filter { !it.tradeDate.isBefore(startDate) && !it.tradeDate.isAfter(endDate) }
                .filter { trn -> leftOut.linesOn(trn.tradeDate).any { it.isFlowEvent(trn) } }
                .map { it.tradeDate }

        return (cashFlowDates + monthlyDates(startDate, endDate) + listOf(startDate, endDate))
            .filter { !it.isBefore(startDate) && !it.isAfter(endDate) }
            .distinct()
            .sorted()
    }

    /** The [boundary] on [day]: two on one that a holding left out is sold out on, as another can begin then. */
    private fun List<LeftOutTime>.linesOn(day: LocalDate): List<TwrBoundary> {
        val covering = filter { it.covers(day) }
        val out = covering.map { it.assetId }.toSet()
        val without = if (out.isEmpty()) boundary else boundary.leavingOut { it.id in out }
        return if (covering.any { it.next == day }) listOf(without, boundary) else listOf(without)
    }

    /**
     * One snapshot per date in [valuationDates], each in [portfolio]'s currency, without
     * what [omitted] names.
     */
    fun replay(
        portfolio: Portfolio,
        transactions: List<Trn>,
        valuationDates: List<LocalDate>,
        prices: HistoricalPrices,
        omitted: Omitted = Omitted(incomeApart = withoutIncomeRate(portfolio, transactions))
    ): List<CachedSnapshot> {
        val inOrder = transactions.withSameDayReversalsRated().sortedWith(TrnType.inTradeOrder)
        val now = ReplayedDay(Positions(portfolio).expecting(inOrder), omitted.leftOut)
        val measured = boundary.leavingOut(omitted.transfers, now::leavesOut)
        val income = IncomeReplay(portfolio, measured, omitted.incomeApart)
        val edge = EdgeCrossings(accumulator, measured, prices)
        val replay = SnapshotReplay(inOrder, prices, edge, measured, income, now)
        return valuationDates.map {
            val snapshot = replay.snapshotOn(it)
            if (it == valuationDates.last()) snapshot.copy(transfers = replay.transfers) else snapshot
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

/** How far a replay is: [positions] with what was entered up to a moment on [day]. */
private class ReplayedDay(
    val positions: Positions,
    private val leftOut: List<LeftOutTime>
) {
    var day: LocalDate = LocalDate.MIN

    fun leavesOut(asset: Asset): Boolean = leftOut.isNotEmpty() && leftOut.leaveOut(asset, day, positions)
}

/**
 * One pass over a portfolio's trns. Positions and running totals advance with each
 * [snapshotOn] call, so dates must be asked for in order.
 */
private class SnapshotReplay(
    private val transactions: List<Trn>,
    private val prices: HistoricalPrices,
    private val edge: EdgeCrossings,
    private val boundary: TwrBoundary,
    private val income: IncomeReplay,
    private val now: ReplayedDay
) {
    private val positions = now.positions
    private val portfolio = positions.portfolio
    private val takenBackSameDay = transactions.takenBackSameDay()
    private var trnIndex = 0

    /** The day of the last trn accumulated. */
    private var lastDay: LocalDate? = null

    /** What was paid in so far. Null from the first flow whose amount is not known. */
    private var netContributions: BigDecimal? = BigDecimal.ZERO
    private var flowOnDay: BigDecimal? = BigDecimal.ZERO

    /** Whether anything measured was below nothing since the snapshot before the one being taken. */
    private var owes = false

    /**
     * Whether money came in from outside, be it an amount that is not known, since a day last ended with nothing
     * left of what was held.
     */
    private var isPaidInto = false

    /** Whether any of that came from anywhere but another portfolio. */
    private var isPaidFromOutside = false
    private var isEmptied = false

    /** The trades that money moved for between this portfolio and another, but for those that are inside. */
    val transfers = mutableSetOf<String>()

    /** Whether any of that went to another portfolio charted together with this one: it is still a stake there. */
    private var hasPassedOn = false

    /**
     * The last day anything measured was dealt in, but for what was taken back, and whether a day before it ended
     * with some of it.
     */
    private var dealtOn: LocalDate? = null
    private var wasHeld = false

    /** Whether units are held that no money ever came in for, or nothing was ever left of what was dealt in. */
    private val isUnpaid get() =
        (!isPaidInto && boundary.held(positions).isNotEmpty()) || (dealtOn != null && !wasHeld)

    /** The day before the next trn, or the one being valued, is over. */
    private fun endDay() {
        val held = boundary.held(positions)
        val isStakeElsewhere = hasPassedOn && isPaidInto
        wasHeld = wasHeld || isStakeElsewhere || held.any { it.quantityValues.getTotal().signum() > 0 }
        val isGone = held.isEmpty() && !isStakeElsewhere
        if (wasHeld && isGone && !isEmptied) {
            isPaidInto = false
            isPaidFromOutside = false
        }
        isEmptied = held.isEmpty()
    }

    fun snapshotOn(valDate: LocalDate): CachedSnapshot {
        owes = boundary.held(positions).any { boundary.owes(positions, it.asset) }
        advanceWhile { it.tradeDate.isBefore(valDate) || (it.tradeDate == valDate && it.trnType == TrnType.SPLIT) }
        endDay()
        now.day = valDate
        val beganUnpaid = isUnpaid
        // Any entry can be on the day of another portfolio's flow, and what it gained or cost is after that.
        val valueBeforeFlow = if (remaining.firstOrNull()?.tradeDate == valDate) growthValueOn(valDate) else null
        flowOnDay = BigDecimal.ZERO
        advanceWhile { it.tradeDate == valDate }
        endDay()
        val marketValue = prices.on(valDate).marketValue(positions, portfolio.currency)
        val measuredValue = prices.on(valDate).marketValue(positions, portfolio.currency, boundary)
        return CachedSnapshot(
            valuationDate = valDate,
            marketValue = marketValue,
            externalCashFlow = flowOnDay,
            netContributions = netContributions,
            cumulativeDividends = income.dividends,
            cumulativeIncome = income.total,
            incomeApart = income.apart,
            holdsUnits = boundary.held(positions).isNotEmpty(),
            valueBeforeFlow = valueBeforeFlow,
            growthValue = measuredValue ?: growthValueOn(valDate),
            measuredValue = measuredValue,
            owes = owes,
            isUnpaid = beganUnpaid || isUnpaid,
            isPaidInto = isPaidInto,
            isPaidFromOutside = isPaidFromOutside,
            leftOutHeld = boundary.leftOutHeld(positions)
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
            if (trn.tradeDate != lastDay) endDay()
            lastDay = trn.tradeDate
            now.day = trn.tradeDate
            if (boundary.measures(trn) && trn !in takenBackSameDay && !trn.statesNothing) dealtOn = trn.tradeDate
            val amount = accumulateFlow(trn)
            owes = owes || listOfNotNull(trn.asset, trn.cashAsset).any { boundary.owes(positions, it) }
            val isMoneyIn = trn !in takenBackSameDay && (amount == null || amount.signum() > 0)
            isPaidInto = isPaidInto || isMoneyIn
            isPaidFromOutside = isPaidFromOutside || (isMoneyIn && trn.funds == null)
            netContributions = netContributions plusKnown amount
            flowOnDay = flowOnDay plusKnown amount
            income.add(trn)
            trnIndex++
        }
    }

    /**
     * Accumulates [trn] and returns the external flow it carries across the TWR boundary, in portfolio
     * currency: zero when it carries none, null when what it carries is not known. See [EdgeCrossings]. What
     * one of its [TwrBoundary.transfers] moves stays inside the portfolios charted together.
     */
    private fun accumulateFlow(trn: Trn): BigDecimal? {
        val crossing = edge.accumulate(trn, positions) ?: return BigDecimal.ZERO
        if (crossing.funds in boundary.transfers) {
            hasPassedOn = hasPassedOn || !crossing.isIn
            return BigDecimal.ZERO
        }
        crossing.funds?.let(transfers::add)
        val units = crossing.units ?: return crossing.money
        val position = positions.getOrThrow(trn.asset)
        return prices.on(trn.tradeDate).unitValue(position, portfolio.currency, crossing.statedRate)?.multiply(units)
    }
}

/** A balance of nothing deals in nothing: whatever it ends was dealt in before it. */
private val Trn.statesNothing get() = trnType == TrnType.BALANCE && statedBalance.signum() == 0

/** Whether [trn] is income of what growth counts. What an asset it leaves out pays is money in from outside. */
private fun TwrBoundary.isEarned(trn: Trn) = trn.trnType.isIncome && !isExcluded(trn.asset) && !isExternalCashFlow(trn)

/** The running sums of what a portfolio earned, with that of the assets [keptApart] names on its own. */
private class IncomeReplay(
    private val portfolio: Portfolio,
    private val boundary: TwrBoundary,
    keptApart: List<LeftOut>
) {
    private val byAsset = keptApart.associateBy({ it.assetId }, { IncomeApart(it) }).toMutableMap()
    val apart: List<IncomeApart> get() = byAsset.values.toList()

    var dividends: BigDecimal = BigDecimal.ZERO
        private set
    var total: BigDecimal = BigDecimal.ZERO
        private set

    fun add(trn: Trn) {
        if (!boundary.isEarned(trn)) return
        val earned = trn.signedAmountIn(portfolio)
        val isDividend = trn.trnType == TrnType.DIVI
        val own = byAsset[trn.asset.id]
        if (own != null) {
            val dividends = if (isDividend) own.dividends + earned else own.dividends
            byAsset[trn.asset.id] = own.copy(dividends = dividends, income = own.income + earned)
        } else if (earned != null) {
            total = total.add(earned)
            if (isDividend) dividends = dividends.add(earned)
        }
    }
}