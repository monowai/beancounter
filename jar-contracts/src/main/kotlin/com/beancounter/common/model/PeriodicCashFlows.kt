package com.beancounter.common.model

import com.beancounter.common.utils.MathUtils
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.util.SortedMap

/**
 * What this trn returned from the holding to its investor, in trade currency: negative when it
 * paid money in. It is the trade amount, which cost and gains use too, signed by type. A
 * dividend, income or expense keeps the sign it was recorded with, so a reversal counts against
 * the original. Any other type has one sign, whichever it was recorded with.
 */
val Trn.returned: BigDecimal
    get() =
        when (trnType) {
            TrnType.SPLIT, TrnType.BALANCE, TrnType.IGNORE -> BigDecimal.ZERO
            TrnType.SELL, TrnType.REDUCE, TrnType.WITHDRAWAL -> moved.abs()
            TrnType.DIVI, TrnType.INCOME, TrnType.EXPENSE, TrnType.COST_ADJUST -> moved
            else -> moved.abs().negate()
        }

/** The money moved, signed as it was recorded: positive when it came from the holding. */
private val Trn.moved: BigDecimal
    get() =
        when {
            tradeAmount.signum() == 0 -> cashInTradeCurrency
            trnType == TrnType.EXPENSE || trnType == TrnType.COST_ADJUST -> tradeAmount.negate()
            else -> tradeAmount
        }

/**
 * The signed cash amount, which is in the currency the trade settled in, taken to trade currency.
 * It stands in for a trade amount that was never recorded. Zero when there is no rate to take it.
 */
private val Trn.cashInTradeCurrency: BigDecimal
    get() =
        when {
            (cashCurrency ?: tradeCurrency).code == tradeCurrency.code -> cashAmount
            tradeCashRate.signum() != 0 -> cashAmount.divide(tradeCashRate, MathContext.DECIMAL64)
            else -> BigDecimal.ZERO
        }

/**
 * Cash flows from transactions and positions, every one in the same currency.
 */
class PeriodicCashFlows {
    /** The current holding cycle: from the position's open, or its re-entry after a sell-out. */
    var cashFlows: MutableList<CashFlow> = mutableListOf()

    /** Cash flows of the cycles that ended in a sell-out, kept for the lifetime IRR. */
    val closedCycles: MutableList<CashFlow> = mutableListOf()

    /**
     * What the current cycle's transactions paid for the holding, as its cost. Money paid to hold it
     * is not in here, and the netting of a day's flows does not change it.
     */
    var paidForHolding: BigDecimal = BigDecimal.ZERO
        private set

    /** [trn]'s cash flow, taken from trade currency at [rate] as its cost is. */
    fun add(
        trn: Trn,
        rate: BigDecimal = BigDecimal.ONE
    ) {
        trn.takeIf { it.asset.market.code != "CASH" }?.let {
            val returned = MathUtils.convert(it.returned, rate)
            val amount = returned.toDouble()
            if (amount != 0.0) {
                if (amount < 0 && it.trnType !in NOT_COST) paidForHolding = paidForHolding.subtract(returned)
                // Dated when the cost was paid: an ADD's cost date can precede its trade date.
                cashFlows.add(
                    CashFlow(
                        amount,
                        it.costPaidOn
                    )
                )
            }
        }
    }

    /**
     * Add a terminal cash flow for valuation purposes.
     *
     * For active positions: adds the current market value as a positive cash flow (what you'd get if sold today)
     * For sold-out positions: no cash flow is added, but historical cash flows are preserved for XIRR calculation
     */
    fun add(
        position: Position,
        date: LocalDate,
        bucket: Position.In = Position.In.TRADE
    ) {
        if (position.quantityValues.hasPosition()) {
            cashFlows.add(
                CashFlow(
                    position.getMoneyValues(bucket).marketValue.toDouble(),
                    date
                )
            )
        }
        // Don't clear cash flows for sold-out positions - we need them for XIRR calculation
    }

    /** Adds [source]'s cash flows, taken to this currency at [rate] and dated as they were. */
    fun addConverted(
        source: PeriodicCashFlows,
        rate: BigDecimal
    ) {
        fun List<CashFlow>.converted() = map { it.copy(amount = it.amount * rate.toDouble()) }
        addAll(source.cashFlows.converted())
        closedCycles.addAll(source.closedCycles.converted())
        paidForHolding = paidForHolding.add(source.paidForHolding.multiply(rate))
    }

    fun addAll(toAdd: List<CashFlow>) {
        cashFlows.addAll(toAdd)
        val net = netByDay()
        cashFlows.clear()
        cashFlows.addAll(net.map { (date, amount) -> CashFlow(amount.toDouble(), date) })
    }

    /**
     * What each day's cash flows come to, oldest first. Added in decimals, so flows that cancel out
     * come to exactly nothing. So does a trace too small for the flows it was added from: large
     * converted amounts have more digits than a cash flow keeps.
     */
    fun netByDay(): SortedMap<LocalDate, BigDecimal> =
        cashFlows
            .groupBy(CashFlow::date)
            .mapValues { (_, flows) -> net(flows.map { BigDecimal.valueOf(it.amount) }) }
            .toSortedMap()

    private fun net(amounts: List<BigDecimal>): BigDecimal {
        val net = amounts.sumOf { it }
        val trace = amounts.sumOf { it.abs() }.multiply(LEAST_SHARE)
        return if (net.abs() <= trace) BigDecimal.ZERO else net
    }

    /** Every cash flow the asset has had: closed cycles, then the current one. */
    fun lifetime(): PeriodicCashFlows = PeriodicCashFlows().also { it.cashFlows.addAll(closedCycles + cashFlows) }

    /** Close the current cycle after a sell-out; the re-entry starts a new one. */
    fun startNewCycle() {
        closedCycles.addAll(cashFlows)
        clear()
    }

    fun clear() {
        cashFlows.clear()
        paidForHolding = BigDecimal.ZERO
    }

    companion object {
        /** Money these take from the investor is no part of the holding's cost. */
        private val NOT_COST = setOf(TrnType.EXPENSE, TrnType.DEDUCTION, TrnType.DIVI, TrnType.INCOME)

        /** A cash flow holds some 16 digits: less than this share of the money moved is not money. */
        private val LEAST_SHARE = BigDecimal("1e-14")
    }
}