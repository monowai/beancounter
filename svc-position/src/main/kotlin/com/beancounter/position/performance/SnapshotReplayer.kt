package com.beancounter.position.performance

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.merged
import com.beancounter.common.model.rateFor
import com.beancounter.common.model.statedBalance
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.expecting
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
    private val cashUtils = CashUtils()

    /**
     * What growth leaves out: holdings of a cost that is not known, and what is outside the [boundary] when there
     * is nothing beside those. A chart of nothing else measures nothing, and says so by naming them.
     */
    fun leftOut(
        portfolio: Portfolio,
        transactions: List<Trn>
    ): List<LeftOut> {
        val unknown = withoutCost(portfolio, transactions)
        if (transactions.any(boundary.leavingOut(unknown)::measures)) return unknown
        val outside =
            transactions
                .filterNot {
                    it.statesNothing
                }.map { it.asset }
                .filter(boundary::isExcluded)
                .distinctBy { it.id }
        return unknown + outside.map { LeftOut.of(it, LeftOut.Reason.NOT_MEASURED) }
    }

    /**
     * The holdings growth leaves out, as what they cost in [portfolio]'s currency is not known. It needs every
     * trn: one that comes late in the series leaves its holding out of all of it. A sale or a dividend with no rate
     * does not: growth is known until its day.
     */
    private fun withoutCost(
        portfolio: Portfolio,
        transactions: List<Trn>
    ): List<LeftOut> {
        val trns = transactions.withSameDayReversalsRated()
        val positions = Positions(portfolio).expecting(trns)
        trns.sortedWith(TrnType.inTradeOrder).forEach { accumulator.accumulate(it, positions) }
        return positions.positions.values
            .filterNot { cashUtils.isCash(it.asset) || boundary.isExcluded(it.asset) }
            .filterNot { it.getMoneyValues(Position.In.PORTFOLIO, portfolio.currency).isPaidInKnown() }
            .map { LeftOut.of(it.asset, LeftOut.Reason.NO_COST) }
    }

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

    /** The assets of [transactions] that growth can measure, but for cash. */
    fun assetIds(transactions: List<Trn>): Set<String> =
        transactions
            .map { it.asset }
            .filterNot { cashUtils.isCash(it) || boundary.isExcluded(it) }
            .map { it.id }
            .toSet()

    /** The accounts in cash of [transactions] that growth can measure. */
    fun cashIds(transactions: List<Trn>): Set<String> =
        transactions
            .flatMap { listOfNotNull(it.asset, it.cashAsset) }
            .filter { cashUtils.isCash(it) && !boundary.isExcluded(it) }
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
        val measured = boundary.leavingOut(omitted.leftOut, omitted.transfers)
        val inOrder = transactions.withSameDayReversalsRated().sortedWith(TrnType.inTradeOrder)
        val income = IncomeReplay(portfolio, measured, omitted.incomeApart)
        val edge = EdgeCrossings(accumulator, measured, prices)
        val replay = SnapshotReplay(portfolio, inOrder, prices, edge, measured, income)
        return valuationDates.map { date ->
            val snapshot = replay.snapshotOn(date)
            if (omitted.leftOut.isEmpty()) snapshot else snapshot.copy(leftOut = omitted.leftOut)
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
    private val edge: EdgeCrossings,
    private val boundary: TwrBoundary,
    private val income: IncomeReplay
) {
    private val positions = Positions(portfolio).expecting(transactions)
    private var trnIndex = 0

    /** What was paid in so far. Null from the first flow whose amount is not known. */
    private var netContributions: BigDecimal? = BigDecimal.ZERO
    private var flowOnDay: BigDecimal? = BigDecimal.ZERO

    /** Whether anything measured was below nothing since the snapshot before the one being taken. */
    private var owes = false

    /** Whether money ever came in from outside, be it an amount that is not known. */
    private var isPaidInto = false

    /** The trades that money moved for between this portfolio and another, at a rate that is not known. */
    private val unratedTransfers = mutableSetOf<String>()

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
        wasHeld = wasHeld || boundary.held(positions).any { it.quantityValues.getTotal().signum() > 0 }
    }

    fun snapshotOn(valDate: LocalDate): CachedSnapshot {
        owes = boundary.held(positions).any { boundary.owes(positions, it.asset) }
        advanceWhile { it.tradeDate.isBefore(valDate) || (it.tradeDate == valDate && it.trnType == TrnType.SPLIT) }
        endDay()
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
            unratedTransfers = unratedTransfers.toSet()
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
            if (!wasHeld && trn.tradeDate != dealtOn) endDay()
            if (boundary.measures(trn) && trn !in positions.takenBack && !trn.statesNothing) dealtOn = trn.tradeDate
            val amount = accumulateFlow(trn)
            owes = owes || listOfNotNull(trn.asset, trn.cashAsset).any { boundary.owes(positions, it) }
            isPaidInto = isPaidInto || amount == null || amount.signum() > 0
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
            isPaidInto = isPaidInto || crossing.isIn
            return BigDecimal.ZERO
        }
        crossing.funds?.takeIf { crossing.money == null }?.let(unratedTransfers::add)
        val units = crossing.units ?: return crossing.money
        val position = positions.getOrThrow(trn.asset)
        val isQuotedAlike = trn.tradeCurrency.code == trn.asset.market.currency.code
        val stated = if (isQuotedAlike) trn.rateFor(Position.In.PORTFOLIO) else null
        return prices.on(trn.tradeDate).unitValue(position, portfolio.currency, stated)?.multiply(units)
    }
}

/** A balance of nothing deals in nothing: whatever it ends was dealt in before it. */
private val Trn.statesNothing get() = trnType == TrnType.BALANCE && statedBalance.signum() == 0

private val earnings = setOf(TrnType.DIVI, TrnType.INCOME)

/** Whether [trn] is income of what growth counts. What an asset it leaves out pays is money in from outside. */
private fun TwrBoundary.isEarned(trn: Trn) =
    trn.trnType in earnings && !isExcluded(trn.asset) && !isExternalCashFlow(trn)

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