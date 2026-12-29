package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceDataPoint
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.Currency
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Portfolio
import com.beancounter.position.irr.GrowthStep
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.TwrCalculator
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * Pure composition step behind [PerformanceService.aggregate]. Combines per-portfolio TWR
 * series into a single composite series in a display currency. No IO.
 *
 * Algorithm (chained sub-period composite, GIPS):
 *   1. Build the union of valuation dates across portfolios.
 *   2. Forward-fill each portfolio's snapshots onto union dates.
 *   3. Convert market value / contributions / dividends to display ccy.
 *   4. For each sub-period [t_{i-1}, t_i]: add up what the portfolios were worth, before and
 *      after the day's flows, and take the growth of that total as [TwrCalculator] does for one
 *      portfolio. Money moved from one of them to another is then no flow at all.
 *   5. cumulative_factor[i] = cumulative_factor[i-1] * sub-period growth.
 *
 * Period-relative metrics (`netContributions`, `cumulativeDividends`,
 * `investmentGain`) are baselined against the first union point, so
 * `series[0]` reports zero for them.
 */
@Component
class AggregatePerformanceComposer(
    private val irrCalculator: IrrCalculator
) {
    fun compose(
        perPortfolio: List<Pair<Portfolio, PerformanceData>>,
        displayCurrency: Currency,
        fxRates: Map<String, BigDecimal>
    ): AggregatedPerformanceResponse {
        val perPortfolioFx = toDisplaySeries(perPortfolio, displayCurrency, fxRates)
        if (perPortfolioFx.isEmpty()) {
            return AggregatedPerformanceResponse(AggregatedPerformanceData(displayCurrency))
        }

        val sortedDates =
            perPortfolioFx
                .flatMap { snaps -> snaps.map { it.date } }
                .toSortedSet()
                .toList()
        val aligned = perPortfolioFx.map { alignToDates(it, sortedDates) }
        val totals = sortedDates.indices.map { i -> totalAt(aligned, i) }
        val cumFactor = chainedFactors(aligned, totals)

        val points = sortedDates.indices.map { i -> toPoint(sortedDates[i], totals[i], totals[0], cumFactor[i]) }
        return AggregatedPerformanceResponse(
            AggregatedPerformanceData(currency = displayCurrency, series = points, xirr = xirr(perPortfolioFx))
        )
    }

    /**
     * Discard empty per-portfolio series. Sort each surviving series by date and convert it to
     * the display currency once. A portfolio currency with no rate fails the aggregate.
     */
    private fun toDisplaySeries(
        perPortfolio: List<Pair<Portfolio, PerformanceData>>,
        displayCurrency: Currency,
        fxRates: Map<String, BigDecimal>
    ): List<List<DisplaySnapshot>> =
        perPortfolio
            .filter { (_, data) -> data.series.isNotEmpty() }
            .map { (portfolio, data) ->
                val rate =
                    fxRates[portfolio.currency.code]
                        ?: throw BusinessException(
                            "No FX rate for ${IsoCurrencyPair(portfolio.currency.code, displayCurrency.code)}"
                        )
                data.series
                    .sortedBy { it.date }
                    .map { p ->
                        DisplaySnapshot(
                            date = p.date,
                            mv = p.marketValue.multiply(rate),
                            contrib = p.netContributions.multiply(rate),
                            divs = p.cumulativeDividends.multiply(rate),
                            beforeFlow = p.valueBeforeFlow?.multiply(rate),
                            holdsUnits = p.holdsUnits
                        )
                    }
            }

    /**
     * Forward-fill one portfolio's snapshots onto the union dates. A portfolio with no snapshot
     * on/before a union date is "inactive" there (mv contribution 0, excluded from weighting).
     */
    private fun alignToDates(
        snaps: List<DisplaySnapshot>,
        dates: List<LocalDate>
    ): List<DisplaySnapshot?> {
        var cursor = -1
        return dates.map { date ->
            while (cursor + 1 < snaps.size && !snaps[cursor + 1].date.isAfter(date)) {
                cursor++
            }
            if (cursor < 0) null else snaps[cursor]
        }
    }

    /** Display-ccy totals across the active portfolios on union date [i]. */
    private fun totalAt(
        aligned: List<List<DisplaySnapshot?>>,
        i: Int
    ): AggregateRow {
        val active = aligned.mapNotNull { it[i] }
        return AggregateRow(
            mv = active.fold(BigDecimal.ZERO) { sum, s -> sum.add(s.mv) },
            contrib = active.fold(BigDecimal.ZERO) { sum, s -> sum.add(s.contrib) },
            divs = active.fold(BigDecimal.ZERO) { sum, s -> sum.add(s.divs) }
        )
    }

    /**
     * Chained sub-period composite TWR factor per union date; see [TwrCalculator.chain]. It cannot be
     * measured on a date the portfolios together are worth less than nothing, or hold units worth nothing.
     */
    private fun chainedFactors(
        aligned: List<List<DisplaySnapshot?>>,
        totals: List<AggregateRow>
    ): List<BigDecimal?> {
        val steps =
            totals.indices.map { i ->
                val before = totals.getOrNull(i - 1)
                val factor = if (before == null) BigDecimal.ONE else subPeriodGrowth(aligned, i)
                GrowthStep(
                    factor = factor.takeIf { isMeasurable(aligned, totals, i) },
                    value = totals[i].mv,
                    paidIn = totals[i].contrib.subtract(before?.contrib ?: totals[i].contrib),
                    holdsUnits = holdsUnits(aligned, i)
                )
            }
        return TwrCalculator.chain(steps)
    }

    private fun holdsUnits(
        aligned: List<List<DisplaySnapshot?>>,
        i: Int
    ): Boolean = aligned.any { it[i]?.holdsUnits == true }

    private fun isMeasurable(
        aligned: List<List<DisplaySnapshot?>>,
        totals: List<AggregateRow>,
        i: Int
    ): Boolean {
        val value = totals[i].mv.signum()
        return value > 0 || (value == 0 && !holdsUnits(aligned, i))
    }

    /** Growth of all the portfolios' money across the sub-period ending at union date [i]. */
    private fun subPeriodGrowth(
        aligned: List<List<DisplaySnapshot?>>,
        i: Int
    ): BigDecimal? {
        var opening = BigDecimal.ZERO
        var closing = BigDecimal.ZERO
        var flow = BigDecimal.ZERO
        var beforeFlow = BigDecimal.ZERO
        for (p in aligned) {
            val prev = p[i - 1]
            val curr = p[i]
            if (prev != null && curr != null) {
                val ownFlow = curr.contrib.subtract(prev.contrib)
                opening = opening.add(prev.mv)
                closing = closing.add(curr.mv)
                flow = flow.add(ownFlow)
                // A snapshot carried forward from an earlier date has no flow today.
                val measured = if (curr === prev) null else curr.beforeFlow
                beforeFlow =
                    beforeFlow.add(measured ?: TwrCalculator.costlessValueBeforeFlow(prev.mv, curr.mv, ownFlow))
            }
        }
        return TwrCalculator.subPeriodFactor(opening, closing, flow, beforeFlow)
    }

    private fun toPoint(
        date: LocalDate,
        row: AggregateRow,
        baseline: AggregateRow,
        cumFactor: BigDecimal?
    ): AggregatedPerformanceDataPoint {
        val periodContrib = row.contrib.subtract(baseline.contrib)
        val periodDivs = row.divs.subtract(baseline.divs)
        val investmentGain =
            row.mv
                .subtract(baseline.mv)
                .subtract(periodContrib)
        return AggregatedPerformanceDataPoint(
            date = date,
            growthOf1000 =
                cumFactor
                    ?.multiply(TwrCalculator.GROWTH_BASE)
                    ?.setScale(GROWTH_OF_1000_SCALE, RoundingMode.HALF_UP),
            cumulativeReturn =
                cumFactor
                    ?.subtract(BigDecimal.ONE)
                    ?.setScale(AGGREGATE_RETURN_SCALE, RoundingMode.HALF_UP),
            marketValue = row.mv.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            netContributions = periodContrib.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            lifetimeContributions = row.contrib.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            cumulativeDividends = periodDivs.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            investmentGain = investmentGain.setScale(MONEY_SCALE, RoundingMode.HALF_UP)
        )
    }

    /**
     * Pool per-portfolio investor cash flows over the window into a single
     * `PeriodicCashFlows` and solve for XIRR via the shared `IrrCalculator`.
     *
     * Sign convention is investor-POV:
     *   - At series[0] (window start): −marketValue (capital invested).
     *   - Between snapshots: −Δ netContributions (deposit = money out of wallet).
     *   - At series[last] (window end): +marketValue (capital realised).
     *
     * Inputs are already FX-converted to the display currency, so all flows
     * land in a single denomination. `IrrCalculator` does not annualise a window
     * under a year, and gives null when the flows have no return.
     */
    private fun xirr(perPortfolioFx: List<List<DisplaySnapshot>>): BigDecimal? {
        val flows = mutableListOf<CashFlow>()
        for (snaps in perPortfolioFx) {
            val first = snaps.first()
            if (first.mv.signum() > 0) {
                flows.add(CashFlow(amount = first.mv.negate().toDouble(), date = first.date))
            }
            for (i in 1 until snaps.size) {
                val delta = snaps[i].contrib.subtract(snaps[i - 1].contrib)
                if (delta.signum() != 0) {
                    flows.add(CashFlow(amount = delta.negate().toDouble(), date = snaps[i].date))
                }
            }
            val last = snaps.last()
            if (last.mv.signum() > 0) {
                flows.add(CashFlow(amount = last.mv.toDouble(), date = last.date))
            }
        }
        val periodic = PeriodicCashFlows()
        periodic.addAll(flows)
        return irrCalculator
            .calculate(
                periodic
            )?.let { BigDecimal.valueOf(it).setScale(XIRR_SCALE, RoundingMode.HALF_UP) }
    }

    private data class DisplaySnapshot(
        val date: LocalDate,
        val mv: BigDecimal,
        val contrib: BigDecimal,
        val divs: BigDecimal,
        val beforeFlow: BigDecimal?,
        val holdsUnits: Boolean
    )

    private data class AggregateRow(
        val mv: BigDecimal,
        val contrib: BigDecimal,
        val divs: BigDecimal
    )

    private companion object {
        const val GROWTH_OF_1000_SCALE = 4
        const val AGGREGATE_RETURN_SCALE = 8
        const val XIRR_SCALE = 6
        const val MONEY_SCALE = 2
    }
}