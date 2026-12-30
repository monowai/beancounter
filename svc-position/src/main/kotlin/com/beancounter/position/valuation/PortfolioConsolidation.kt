package com.beancounter.position.valuation

import com.beancounter.client.services.StaticService
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Crossing
import com.beancounter.common.model.HeldSpan
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioBreakdown
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.recordCrossing
import com.beancounter.common.model.spanTo
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.marketvalue.AverageCost
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Sums independently accumulated per-portfolio positions into one set of positions
 * that reports as the request's context portfolio.
 *
 * Each portfolio is accumulated on its own first. Merging every portfolio's trns into
 * one stream and re-accumulating it double-applied any corporate action recorded per
 * portfolio: a 4:1 split written into each holding portfolio compounded across the
 * combined balance, and a SELL in one portfolio drew down a pooled average cost that
 * included another portfolio's lot.
 */
@Component
class PortfolioConsolidation(
    private val staticService: StaticService
) {
    private val averageCost = AverageCost()

    /** The portfolio [request]'s aggregate reports as: every portfolio is accumulated in its currencies. */
    fun context(request: AggregateValuationRequest): Portfolio =
        request.contextPortfolio { code ->
            staticService.getCurrency(code) ?: throw BusinessException("Unknown currency $code")
        }

    /**
     * [perPortfolio], each accumulated in [context]'s currencies, summed as [context]. Each aggregated
     * position carries the quantity every contributing portfolio holds. Quantities, cost and cash-flow
     * history add directly. Market value, gains and IRR are (re)derived later by valuation.
     */
    fun consolidate(
        context: Portfolio,
        perPortfolio: List<Pair<Portfolio, Positions>>
    ): Positions {
        val sources = perPortfolio.map { it.second }
        val aggregated = Positions(context)
        sources.flatMap { it.positions.entries }.groupBy({ it.key }, { it.value }).values.forEach { holdings ->
            val target = aggregated.getOrCreate(holdings.first().asset)
            holdings.forEach { target.addHolding(it) }
            target.addCycles(holdings)
            // Restate unit cost from the summed basis so display stays consistent.
            target.moneyValues.values.forEach {
                it.averageCost = averageCost.value(it.costBasis, target.quantityValues.getTotal())
            }
        }
        sources.crossingsTogether().forEach(aggregated::recordCrossing)
        applyPortfolioBreakdown(aggregated, perPortfolio)
        return aggregated
    }

    /**
     * For each contributing portfolio, record the asset quantity it holds and
     * attach that list to the matching aggregated position. Portfolios with
     * zero net quantity in an asset are skipped.
     */
    private fun applyPortfolioBreakdown(
        aggregated: Positions,
        perPortfolioPositions: List<Pair<Portfolio, Positions>>
    ) {
        if (!aggregated.hasPositions()) return

        val breakdownByAsset = mutableMapOf<String, MutableList<PortfolioBreakdown>>()
        perPortfolioPositions.forEach { (portfolio, positions) ->
            positions.positions.values.forEach { position ->
                val quantity = position.quantityValues.getTotal()
                if (quantity.signum() == 0) return@forEach
                breakdownByAsset
                    .getOrPut(position.asset.id) { mutableListOf() }
                    .add(
                        PortfolioBreakdown(
                            portfolioId = portfolio.id,
                            portfolioCode = portfolio.code,
                            portfolioName = portfolio.name,
                            quantity = quantity,
                            held = position.held.toMap()
                        )
                    )
            }
        }

        aggregated.positions.values.forEach { position ->
            breakdownByAsset[position.asset.id]?.let { position.portfolioBreakdown = it.toList() }
        }
    }
}

/** What crossed the edge of them all: cash that one moved to settle a trade of another stayed inside. */
private fun List<Positions>.crossingsTogether(): List<Crossing> {
    val funded = flatMap { positions -> positions.crossings.mapNotNull { it.funds }.distinct() }
    val inside =
        funded
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
    return flatMap { it.crossings }.filterNot { it.funds in inside }
}

private fun Position.addHolding(source: Position) {
    quantityValues.add(source.quantityValues)
    earmarkedQuantity = earmarkedQuantity.add(source.earmarkedQuantity)
    deals.addAll(source.deals)
    splits.addAll(source.splits)
    source.moneyValues.forEach { (bucket, values) -> getMoneyValues(bucket, values.currency).add(values) }
    // Per-broker holdings survive aggregation so the UI can cap
    // a sell at what the chosen broker actually holds.
    source.held.forEach(::addHeld)
    source.subAccounts.forEach { (code, balance) -> subAccounts.merge(code, balance, BigDecimal::add) }
}

/** Adds [source]'s cost and flow totals, in the same currency. */
private fun MoneyValues.add(source: MoneyValues) {
    costValue = costValue plusKnown source.costValue
    costBasis = costBasis plusKnown source.costBasis
    purchases = purchases plusKnown source.purchases
    sales = sales plusKnown source.sales
    dividends = dividends plusKnown source.dividends
    expenses = expenses plusKnown source.expenses
    realisedGain = realisedGain plusKnown source.realisedGain
}

/**
 * The dates and cash flows of [holdings] together. What one portfolio sold out of is still the holding
 * they have together while another keeps its units, so their current cycle opens when none of them held any.
 * What one of them earned or paid while it held none itself is of the cycle they were in together then.
 */
private fun Position.addCycles(holdings: List<Position>) {
    dateValues.firstTransaction = holdings.mapNotNull { it.dateValues.firstTransaction }.minOrNull()
    val spans = holdings.flatMap { it.spans() }.sortedWith(compareBy({ it.held.from }, { it.held.to }))
    val before = currentCycle(spans)
    val current = spans.drop(before)
    val first = current.firstOrNull()?.held
    dateValues.opened = first?.opened
    holdings.forEach { source ->
        val cyclesBefore = spans.take(before).count { it.holding === source }
        val isClosed = { entry: PeriodicCashFlows.Entry ->
            if (holdings.size > 1 && entry.isUnheld && first != null) {
                before > 0 && entry.isBefore(first.from)
            } else {
                entry.cycle < cyclesBefore
            }
        }
        distinctCurrencies().forEach { cashFlowsIn(it).add(source.cashFlowsIn(it), isClosed) }
    }
}

/** What is earned on the day of a purchase was earned by what was held before it; see [TrnType.sameDayOrder]. */
private fun PeriodicCashFlows.Entry.isBefore(opened: LocalDate) = date < opened || (date == opened && isIncome)

/** One time that [holding] was held. */
private class Span(
    val holding: Position,
    val held: HeldSpan
)

/** Each time it was held: none when all it had was a dividend or a cost. */
private fun Position.spans(): List<Span> {
    if (quantityValues.getTotal().signum() == 0 && quantityValues.sold.signum() == 0 && dateValues.closed == null) {
        return emptyList()
    }
    val end = if (quantityValues.hasPosition()) LocalDate.MAX else dateValues.closed ?: dateValues.last
    return (soldOutSpans + listOfNotNull(spanTo(end))).map { Span(this, it) }
}

/**
 * Which of [spans], in date order, starts the last unbroken run of them. One that starts on the day the others
 * end carries on when another portfolio held or bought that day, and starts anew when the same one bought again.
 */
private fun currentCycle(spans: List<Span>): Int {
    var start = 0
    var end = LocalDate.MIN
    spans.forEachIndexed { index, span ->
        val (_, from, to) = span.held
        if (from > end || (from == end && spans.areOfOneHoldingOn(end))) start = index
        end = maxOf(end, to)
    }
    return start
}

private fun List<Span>.areOfOneHoldingOn(day: LocalDate) =
    filter { day in it.held.from..it.held.to }.distinctBy { it.holding }.size == 1