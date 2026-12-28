package com.beancounter.common.model

import com.beancounter.common.utils.convertedAt
import java.math.BigDecimal
import java.time.LocalDate
import java.util.SortedMap

/**
 * Cash flows from transactions and positions, every one in the same currency.
 */
class PeriodicCashFlows {
    /** The current holding cycle: from the position's open, or its re-entry after a sell-out. */
    var cashFlows: MutableList<CashFlow> = mutableListOf()

    /** Cash flows of the cycles that ended in a sell-out, kept for the lifetime IRR. */
    val closedCycles: MutableList<CashFlow> = mutableListOf()

    /** False when the amount of a flow in the current cycle is not known: there is no return to work out. */
    var isKnown: Boolean = true
        private set
    private var closedCyclesKnown = true

    /** [trn]'s cash flow, taken from trade currency at [rate] as its cost is. */
    fun add(
        trn: Trn,
        rate: BigDecimal? = BigDecimal.ONE
    ) {
        trn.takeIf { it.asset.market.code != "CASH" }?.let {
            // Dated when the cost was paid: an ADD's cost date can precede its trade date.
            add(it.returned convertedAt rate, it.costPaidOn)
        }
    }

    /** A flow of [amount] on [date]; null when what it came to is not known. */
    fun add(
        amount: BigDecimal?,
        date: LocalDate
    ) {
        if (amount == null) {
            isKnown = false
        } else if (amount.signum() != 0) {
            cashFlows.add(CashFlow(amount.toDouble(), date))
        }
    }

    /** Adds [source]'s flows, those of closed cycles as such, at [rate] and dated as they were. */
    fun addConverted(
        source: PeriodicCashFlows,
        rate: BigDecimal?
    ) {
        val closed = source.closedCycles.at(rate)
        val current = source.cashFlows.at(rate)
        addAll(current.orEmpty())
        closedCycles.addAll(closed.orEmpty())
        isKnown = isKnown && source.isKnown && current != null
        closedCyclesKnown = closedCyclesKnown && source.closedCyclesKnown && closed != null
    }

    private fun List<CashFlow>.at(rate: BigDecimal?): List<CashFlow>? =
        if (isEmpty()) this else rate?.toDouble()?.let { by -> map { it.copy(amount = it.amount * by) } }

    /**
     * Add a terminal cash flow for valuation purposes.
     *
     * For active positions: adds the current market value as a positive cash flow (what you'd get if sold today).
     * One whose value is not known adds none, and has no IRR.
     * For sold-out positions: no cash flow is added, but historical cash flows are preserved for XIRR calculation
     */
    fun add(
        position: Position,
        date: LocalDate,
        bucket: Position.In = Position.In.TRADE
    ) {
        if (position.quantityValues.hasPosition()) {
            position.getMoneyValues(bucket).marketValue?.let { cashFlows.add(CashFlow(it.toDouble(), date)) }
        }
        // Don't clear cash flows for sold-out positions - we need them for XIRR calculation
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
    fun lifetime(): PeriodicCashFlows =
        PeriodicCashFlows().also {
            it.cashFlows.addAll(closedCycles + cashFlows)
            it.isKnown = isKnown && closedCyclesKnown
        }

    /** Close the current cycle after a sell-out; the re-entry starts a new one. */
    fun startNewCycle() {
        closedCycles.addAll(cashFlows)
        cashFlows.clear()
        closedCyclesKnown = closedCyclesKnown && isKnown
        isKnown = true
    }

    companion object {
        /** A cash flow holds some 16 digits: less than this share of the money moved is not money. */
        private val LEAST_SHARE = BigDecimal("1e-14")
    }
}