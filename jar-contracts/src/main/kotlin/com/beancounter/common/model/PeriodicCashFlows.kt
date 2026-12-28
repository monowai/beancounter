package com.beancounter.common.model

import com.beancounter.common.utils.MathUtils
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate

/**
 * What this trn returned from the holding to its investor, in trade currency: negative when it
 * paid money in. It is the trade amount, which cost and gains use too, signed by type. A
 * dividend, income or expense keeps the sign it was recorded with, so a reversal counts against
 * the original.
 */
private val Trn.returned: BigDecimal
    get() =
        when (trnType) {
            TrnType.SPLIT, TrnType.BALANCE, TrnType.IGNORE -> BigDecimal.ZERO
            else -> if (tradeAmount.signum() == 0) cashInTradeCurrency else signedTradeAmount
        }

private val Trn.signedTradeAmount: BigDecimal
    get() =
        when (trnType) {
            TrnType.SELL, TrnType.REDUCE, TrnType.WITHDRAWAL -> tradeAmount.abs()
            TrnType.DIVI, TrnType.INCOME -> tradeAmount
            TrnType.EXPENSE, TrnType.COST_ADJUST -> tradeAmount.negate()
            else -> tradeAmount.abs().negate()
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
    private var firstTransactionDate: LocalDate? = null

    /** [trn]'s cash flow, taken from trade currency at [rate] and rounded as its cost is. */
    fun add(
        trn: Trn,
        rate: BigDecimal = BigDecimal.ONE
    ) {
        trn.takeIf { it.asset.market.code != "CASH" }?.let {
            if (firstTransactionDate == null) {
                firstTransactionDate = it.tradeDate
            }
            val amount = MathUtils.nullSafe(MathUtils.multiply(it.returned, rate)).toDouble()
            // A sale for nothing is still when the money put in stopped being held.
            if (amount != 0.0 || it.trnType == TrnType.SELL) {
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

    fun addAll(toAdd: List<CashFlow>) {
        val dateToAmountMap =
            (cashFlows + toAdd)
                .groupBy(CashFlow::date)
                .mapValues { (_, cashFlows) -> cashFlows.sumOf(CashFlow::amount) }
        clear()
        cashFlows.addAll(
            dateToAmountMap.map { (date, amount) ->
                CashFlow(
                    amount,
                    date
                )
            }
        )
    }

    /** Every cash flow the asset has had: closed cycles, then the current one. */
    fun lifetime(): PeriodicCashFlows = PeriodicCashFlows().also { it.cashFlows.addAll(closedCycles + cashFlows) }

    /** Close the current cycle after a sell-out; the re-entry starts a new one. */
    fun startNewCycle() {
        closedCycles.addAll(cashFlows)
        cashFlows.clear()
    }

    fun clear() {
        cashFlows.clear()
    }
}