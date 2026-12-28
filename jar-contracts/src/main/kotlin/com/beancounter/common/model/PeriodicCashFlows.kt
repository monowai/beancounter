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

    /** Where each closed cycle ends in [closedCycles]. */
    private val cycleEnds = mutableListOf<Int>()

    /** False when the amount of a flow in the current cycle is not known: there is no return to work out. */
    var isKnown: Boolean = true
        private set
    private var closedCyclesKnown = true

    /** What trns of the current cycle moved: an entry and its reversal must find each other, in either order. */
    private val recorded = mutableListOf<Recorded>()

    private class Recorded(
        val type: TrnType,
        val isReversal: Boolean,
        val flow: CashFlow
    ) {
        fun isTakenBackBy(other: Recorded) =
            type == other.type &&
                isReversal != other.isReversal &&
                flow == other.flow.copy(amount = -other.flow.amount)
    }

    /**
     * [trn]'s cash flow, taken from trade currency at [rate] as its cost is. An entry and its reversal of
     * the same day moved no money: a trace of them would lengthen the period and add to what was paid in.
     */
    fun add(
        trn: Trn,
        rate: BigDecimal? = BigDecimal.ONE
    ) {
        trn.takeIf { it.asset.market.code != "CASH" }?.let {
            // Dated when the cost was paid: an ADD's cost date can precede its trade date.
            val amount = it.returned convertedAt rate
            if (amount == null || amount.signum() == 0) {
                add(amount, it.costPaidOn)
            } else {
                record(Recorded(it.trnType, it.isReversal, CashFlow(amount.toDouble(), it.costPaidOn)))
            }
        }
    }

    private fun record(entry: Recorded) {
        val counterpart = recorded.firstOrNull { it.isTakenBackBy(entry) }
        if (counterpart == null) {
            recorded.add(entry)
            cashFlows.add(entry.flow)
        } else {
            recorded.remove(counterpart)
            cashFlows.remove(counterpart.flow)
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

    /**
     * Adds [source]'s flows, dated as they were, its first [closed] cycles as closed ones. Once flows
     * change cycle, which one an amount that is not known belongs to is not known either.
     */
    fun add(
        source: PeriodicCashFlows,
        closed: Int = source.cycleEnds.size
    ) {
        val flows = source.closedCycles + source.cashFlows
        val end = if (closed > source.cycleEnds.size) flows.size else source.cycleEnds.getOrElse(closed - 1) { 0 }
        closedCycles.addAll(flows.take(end))
        cashFlows.addAll(flows.drop(end))
        val sameCycles = closed == source.cycleEnds.size
        isKnown = isKnown && source.isKnown && (sameCycles || source.closedCyclesKnown)
        closedCyclesKnown = closedCyclesKnown && source.closedCyclesKnown && (sameCycles || source.isKnown)
    }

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
        cycleEnds.add(closedCycles.size)
        cashFlows.clear()
        recorded.clear()
        closedCyclesKnown = closedCyclesKnown && isKnown
        isKnown = true
    }

    companion object {
        /** A cash flow holds some 16 digits: less than this share of the money moved is not money. */
        private val LEAST_SHARE = BigDecimal("1e-14")
    }
}