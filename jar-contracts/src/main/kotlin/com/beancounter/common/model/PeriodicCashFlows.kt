package com.beancounter.common.model

import com.beancounter.common.utils.convertedAt
import java.math.BigDecimal
import java.time.LocalDate
import java.util.SortedMap

/** A cash flow holds some 16 digits: less than this share of the money moved is not money. */
private val LEAST_SHARE = BigDecimal("1e-14")

private fun net(amounts: List<BigDecimal>): BigDecimal {
    val net = amounts.sumOf { it }
    val trace = amounts.sumOf { it.abs() }.multiply(LEAST_SHARE)
    return if (net.abs() <= trace) BigDecimal.ZERO else net
}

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
    val isKnown: Boolean get() = unknown.isEmpty()

    /** The flows of the current cycle whose amount is not known, and those of each closed one. */
    private val unknown = mutableListOf<Entry>()
    private val unknownBefore = mutableListOf<List<Entry>>()

    /**
     * What was earned, paid or adjusted while no units were held, and whether it is income: a dividend after a
     * sale, a cost before a purchase.
     */
    private val unheld = mutableMapOf<CashFlow, Boolean>()

    /** A flow as [add] places it in a cycle of a holding that several have together. */
    data class Entry(
        val date: LocalDate,
        /** Whether it is of what was held before the purchases of its day; see [TrnType.sameDayOrder]. */
        val isIncome: Boolean,
        /** Which cycle of its own holding it is in, from 0. */
        val cycle: Int,
        val isUnheld: Boolean
    )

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
     * [isUnheld] when it is of a time that no units were held.
     */
    fun add(
        trn: Trn,
        rate: BigDecimal? = BigDecimal.ONE,
        isUnheld: Boolean = false
    ) {
        trn.takeIf { it.asset.market.code != "CASH" }?.let {
            // Dated when the cost was paid: an ADD's cost date can precede its trade date.
            val amount = it.returned convertedAt rate
            if (amount == null) {
                unknown.add(Entry(it.costPaidOn, it.trnType.isIncome, cycleEnds.size, isUnheld))
            } else if (amount.signum() != 0) {
                val flow = CashFlow(amount.toDouble(), it.costPaidOn)
                if (isUnheld) unheld[flow] = it.trnType.isIncome
                record(Recorded(it.trnType, it.isReversal, flow))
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
            unknown.add(Entry(date, isIncome = false, cycleEnds.size, isUnheld = false))
        } else if (amount.signum() != 0) {
            cashFlows.add(CashFlow(amount.toDouble(), date))
        }
    }

    /** Adds [source]'s flows, dated as they were, those that [isClosed] says to the closed cycles. */
    fun add(
        source: PeriodicCashFlows,
        isClosed: (Entry) -> Boolean = { it.cycle < source.cycleEnds.size }
    ) {
        val (closed, current) = source.entries().partition { (_, entry) -> isClosed(entry) }
        closedCycles.addAll(closed.map { it.first })
        cashFlows.addAll(current.map { it.first })
        val (before, now) = (source.unknownBefore.flatten() + source.unknown).partition(isClosed)
        unknownBefore.add(before)
        unknown.addAll(now)
    }

    private fun entries(): List<Pair<CashFlow, Entry>> =
        (closedCycles + cashFlows).mapIndexed { index, flow ->
            val cycle = cycleEnds.count { it <= index }
            flow to Entry(flow.date, isIncome = unheld[flow] == true, cycle, isUnheld = flow in unheld)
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

    /** Every cash flow the asset has had: closed cycles, then the current one. */
    fun lifetime(): PeriodicCashFlows =
        PeriodicCashFlows().also {
            it.cashFlows.addAll(closedCycles + cashFlows)
            it.unknown.addAll(unknownBefore.flatten() + unknown)
        }

    /** Close the current cycle after a sell-out; the re-entry starts a new one. */
    fun startNewCycle() {
        closedCycles.addAll(cashFlows)
        cycleEnds.add(closedCycles.size)
        cashFlows.clear()
        recorded.clear()
        unknownBefore.add(unknown.toList())
        unknown.clear()
    }
}