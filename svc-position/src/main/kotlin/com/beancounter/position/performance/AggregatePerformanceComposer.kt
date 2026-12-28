package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceDataPoint
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.Currency
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Portfolio
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.irr.GrowthChain
import com.beancounter.position.irr.GrowthDay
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
 *   1. Take every portfolio valued on the same dates.
 *   2. Convert market value / contributions / dividends to display ccy.
 *   3. For each sub-period [t_{i-1}, t_i]: add up what the portfolios were worth, before and
 *      after the day's flows, and take the growth of that total as [TwrCalculator] does for one
 *      portfolio. Money moved from one of them to another is then no flow at all.
 *   4. cumulative_factor[i] = cumulative_factor[i-1] * sub-period growth.
 *
 * Period-relative metrics (`netContributions`, `cumulativeDividends`,
 * `investmentGain`) are baselined against the first point, so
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
        val perPortfolioFx = toDisplaySeries(perPortfolio, fxRates)
        if (perPortfolioFx.isEmpty()) {
            return AggregatedPerformanceResponse(AggregatedPerformanceData(displayCurrency))
        }

        val dates = perPortfolioFx.first().map { it.date }
        require(perPortfolioFx.all { snaps -> snaps.map { it.date } == dates }) {
            "Portfolios can only be added up on days that each of them is valued"
        }
        val totals = dates.indices.map { i -> totalOf(perPortfolioFx.map { it[i] }) }
        val cumFactor = chainedFactors(perPortfolioFx, totals)

        val firstKnown = totals.firstOrNull { it.mv != null }
        val points = dates.indices.map { i -> toPoint(dates[i], totals[i], totals[0], firstKnown, cumFactor[i]) }
        return AggregatedPerformanceResponse(
            AggregatedPerformanceData(currency = displayCurrency, series = points, xirr = xirr(perPortfolioFx))
        )
    }

    /**
     * Discard empty per-portfolio series. Sort each surviving series by date and convert it to
     * the display currency once. The amounts of a portfolio whose currency has no rate are not known.
     */
    private fun toDisplaySeries(
        perPortfolio: List<Pair<Portfolio, PerformanceData>>,
        fxRates: Map<String, BigDecimal>
    ): List<List<DisplaySnapshot>> =
        perPortfolio
            .filter { (_, data) -> data.series.isNotEmpty() }
            .map { (portfolio, data) ->
                val rate = fxRates[portfolio.currency.code]
                data.series
                    .sortedBy { it.date }
                    .map { p ->
                        DisplaySnapshot(
                            date = p.date,
                            mv = p.marketValue convertedAt rate,
                            contrib = p.netContributions convertedAt rate,
                            divs = p.cumulativeDividends convertedAt rate,
                            beforeFlow = p.valueBeforeFlow convertedAt rate,
                            holdsUnits = p.holdsUnits,
                            growthValue = p.growthValue convertedAt rate
                        )
                    }
            }

    /** All the portfolios' money on one day. */
    private fun totalOf(onDay: List<DisplaySnapshot>) =
        AggregateRow(
            mv = onDay.map { it.mv }.sumKnown(),
            contrib = onDay.map { it.contrib }.sumKnown(),
            divs = onDay.map { it.divs }.sumKnown(),
            holdsUnits = onDay.any { it.holdsUnits },
            growthValue = onDay.map { it.growthValue }.sumKnown()
        )

    /**
     * Chained sub-period composite TWR factor per date, starting at 1 on the first whose value is
     * known; see [GrowthChain]. Null on a date whose value is not known, and from the first date the
     * portfolios together are worth less than nothing, or hold units worth nothing.
     */
    private fun chainedFactors(
        perPortfolio: List<List<DisplaySnapshot>>,
        totals: List<AggregateRow>
    ): List<BigDecimal?> {
        val chain = GrowthChain()
        return totals.mapIndexed { i, total ->
            val steps = if (i == 0) emptyList() else perPortfolio.map { Step(it[i - 1], it[i]) }
            chain.next(
                GrowthDay(
                    value = total.mv,
                    flow = steps.map { it.flow }.sumKnown(),
                    valueBeforeFlow = steps.map { it.beforeFlow }.sumKnown(),
                    holdsUnits = total.holdsUnits,
                    growthValue = total.growthValue
                )
            )
        }
    }

    /** One portfolio's move from one day to the next. */
    private class Step(
        prev: DisplaySnapshot,
        curr: DisplaySnapshot
    ) {
        val flow: BigDecimal? = curr.contrib minusKnown prev.contrib

        /** What it held before the flow. */
        val beforeFlow: BigDecimal? =
            when {
                curr.beforeFlow != null || flow?.signum() == 0 -> curr.beforeFlow ?: curr.growthValue
                prev.mv?.signum() == 0 -> BigDecimal.ZERO
                else -> curr.growthValue minusKnown flow
            }
    }

    private fun toPoint(
        date: LocalDate,
        row: AggregateRow,
        baseline: AggregateRow,
        firstKnown: AggregateRow?,
        cumFactor: BigDecimal?
    ): AggregatedPerformanceDataPoint {
        val periodContrib = row.contrib minusKnown baseline.contrib
        val periodDivs = row.divs minusKnown baseline.divs
        val investmentGain =
            row.mv minusKnown firstKnown?.mv minusKnown (row.contrib minusKnown firstKnown?.contrib)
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
            marketValue = row.mv?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            netContributions = periodContrib?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            lifetimeContributions = row.contrib?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            cumulativeDividends = periodDivs?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            investmentGain = investmentGain?.setScale(MONEY_SCALE, RoundingMode.HALF_UP)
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
     * Null too when what was held at either end, or paid in between, is not known.
     */
    private fun xirr(perPortfolioFx: List<List<DisplaySnapshot>>): BigDecimal? {
        val flows = perPortfolioFx.flatMap(::investorFlows)
        if (flows.any { (_, amount) -> amount == null }) return null
        val periodic = PeriodicCashFlows()
        periodic.addAll(
            flows.mapNotNull { (date, amount) ->
                amount?.takeIf { it.signum() != 0 }?.let { CashFlow(it.toDouble(), date) }
            }
        )
        return irrCalculator
            .calculate(periodic)
            ?.let { BigDecimal.valueOf(it).setScale(XIRR_SCALE, RoundingMode.HALF_UP) }
    }

    /** One portfolio's flows for [xirr]; an amount is null when it is not known. */
    private fun investorFlows(snaps: List<DisplaySnapshot>): List<Pair<LocalDate, BigDecimal?>> {
        val opening = snaps.first()
        val closing = snaps.last()
        val paidIn = snaps.zipWithNext { from, to -> to.date to (from.contrib minusKnown to.contrib) }
        return listOf(opening.date to opening.mv?.max(BigDecimal.ZERO)?.negate()) +
            paidIn +
            (closing.date to closing.mv?.max(BigDecimal.ZERO))
    }

    private data class DisplaySnapshot(
        val date: LocalDate,
        val mv: BigDecimal?,
        val contrib: BigDecimal?,
        val divs: BigDecimal?,
        val beforeFlow: BigDecimal?,
        val holdsUnits: Boolean,
        val growthValue: BigDecimal?
    )

    private data class AggregateRow(
        val mv: BigDecimal?,
        val contrib: BigDecimal?,
        val divs: BigDecimal?,
        val holdsUnits: Boolean,
        val growthValue: BigDecimal?
    )

    private companion object {
        const val GROWTH_OF_1000_SCALE = 4
        const val AGGREGATE_RETURN_SCALE = 8
        const val XIRR_SCALE = 6
        const val MONEY_SCALE = 2
    }
}