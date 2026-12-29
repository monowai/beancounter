package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceDataPoint
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.Currency
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.merged
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.irr.Funding
import com.beancounter.position.irr.GrowthDay
import com.beancounter.position.irr.GrowthRun
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.irr.linked
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * Pure composition step behind [PerformanceService.aggregate]. Combines per-portfolio TWR
 * series, all in the display currency, into a single composite series. No IO.
 *
 * Algorithm (chained sub-period composite, GIPS):
 *   1. Take every portfolio valued on the same dates.
 *   2. For each sub-period [t_{i-1}, t_i]: add up what the portfolios were worth, before and
 *      after the day's flows, and take the growth of that total as [TwrCalculator] does for one
 *      portfolio. Money moved from one of them to another is then no flow at all.
 *   3. cumulative_factor[i] = cumulative_factor[i-1] * sub-period growth.
 *
 * Period-relative metrics (`netContributions`, `cumulativeDividends`,
 * `cumulativeIncome`, `investmentGain`) are baselined against the first point, so
 * `series[0]` reports zero for them.
 */
@Component
class AggregatePerformanceComposer(
    private val irrCalculator: IrrCalculator
) {
    /** Growth runs over every date the portfolios are valued on; a point is given for those [isShown]. */
    fun compose(
        perPortfolio: List<Pair<Portfolio, PerformanceData>>,
        displayCurrency: Currency,
        isShown: (LocalDate) -> Boolean = { true }
    ): AggregatedPerformanceResponse =
        composeRuns(
            listOf(ChartRun(LocalDate.MIN, perPortfolio.map { (_, data) -> ChartPart(data) })),
            displayCurrency,
            isShown
        )

    /** [compose] of portfolios that do not leave out the same holdings on every day; see [ChartRun]. */
    fun composeRuns(
        perRun: List<ChartRun>,
        displayCurrency: Currency,
        isShown: (LocalDate) -> Boolean
    ): AggregatedPerformanceResponse {
        val runs = perRun.map { Together(it.from, it.parts) }
        val dates = runs.first().dates
        if (dates.isEmpty()) return AggregatedPerformanceResponse(AggregatedPerformanceData(displayCurrency))
        val factors = runs.map { GrowthRun(it.first, it.growthDays()) }.linked()
        val lastDays = runs.drop(1).map { it.first - 1 } + dates.lastIndex
        val shown =
            runs.zip(lastDays) { run, last -> run to (run.first..last).filter { isShown(dates[it]) } }
        return AggregatedPerformanceResponse(
            AggregatedPerformanceData(
                currency = displayCurrency,
                series = shown.flatMap { (run, days) -> days.map { run.pointOn(it, factors[it]) } },
                xirr = runs.last().run { if (tells.isMeasured) xirr(perPortfolio) else null },
                leftOut = shown.flatMap { (run, days) -> run.leftOutOn(days) }.merged(),
                incomeLeftOut = runs.last().income.leftOutOn(dates.lastIndex)
            )
        )
    }

    /** What portfolios come to together on every day of a chart, of which the days since [from] count. */
    private inner class Together(
        from: LocalDate,
        parts: List<ChartPart>
    ) {
        private val sorted =
            parts.map { part ->
                val data = part.data.copy(series = part.data.series.sortedBy { it.date })
                ChartPart(data, part.measuredFrom, part.cashFrom, part.leftOutFrom)
            }
        val perPortfolio = toDisplaySeries(sorted.map { it.data })
        val dates = perPortfolio.firstOrNull().orEmpty().map { it.date }

        init {
            require(perPortfolio.all { snaps -> snaps.map { it.date } == dates }) {
                "Portfolios can only be added up on days that each of them is valued"
            }
        }

        val first = dates.indexOfFirst { it >= from }
        private val totals = dates.indices.map { i -> totalOf(perPortfolio.map { it[i] }) }
        private val firstKnown = totals.firstOrNull { it.mv != null }
        val tells = ChartDays(totals.map { ChartDay(it.holdsUnits, it.leftOutHeld, it.contrib) })
        val income = IncomeLines(sorted, tells, isSinceStart = true)

        fun growthDays(): List<GrowthDay> = growthDays(perPortfolio, totals)

        fun pointOn(
            day: Int,
            factor: BigDecimal?
        ): AggregatedPerformanceDataPoint {
            val growth = factor.takeIf { tells.tellGrowth(day) }
            val point =
                toPoint(dates[day], totals[day], totals[0], firstKnown, growth).copy(
                    cumulativeDividends = income.dividends(day)?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
                    cumulativeIncome = income.income(day)?.setScale(MONEY_SCALE, RoundingMode.HALF_UP)
                )
            return if (tells.tellMoney(day)) point else point.withoutMoney()
        }

        fun leftOutOn(days: List<Int>): List<LeftOut> =
            if (days.isEmpty()) emptyList() else tells.naming(sorted.flatMap { it.data.leftOut }.merged(), days)
    }

    /** Discard empty per-portfolio series. Sort each surviving series by date. */
    private fun toDisplaySeries(perPortfolio: List<PerformanceData>): List<List<DisplaySnapshot>> =
        perPortfolio
            .filter { it.series.isNotEmpty() }
            .map { data ->
                data.series
                    .sortedBy { it.date }
                    .map { p ->
                        DisplaySnapshot(
                            date = p.date,
                            mv = p.measuredValue,
                            marketValue = p.marketValue,
                            contrib = p.netContributions,
                            beforeFlow = p.valueBeforeFlow,
                            flowOnDay = p.flowOnDay,
                            holdsUnits = p.holdsUnits,
                            growthValue = p.growthValue,
                            isUnpaid = p.isUnpaid,
                            isPaidInto = p.isPaidInto,
                            leftOutHeld = p.leftOutHeld
                        )
                    }
            }

    /** All the portfolios' money on one day. */
    private fun totalOf(onDay: List<DisplaySnapshot>) =
        AggregateRow(
            mv = onDay.map { it.mv }.sumKnown(),
            marketValue = onDay.map { it.marketValue }.sumKnown(),
            contrib = onDay.map { it.contrib }.sumKnown(),
            holdsUnits = onDay.any { it.holdsUnits },
            growthValue = onDay.map { it.growthValue }.sumKnown(),
            isUnpaid = onDay.any { it.isUnpaid } && onDay.none { !it.isUnpaid && (it.holdsUnits || it.isPaidInto) },
            isPaidInto = onDay.any { it.isPaidInto },
            leftOutHeld = onDay.flatMap { it.leftOutHeld }.toSet()
        )

    /** What growth is linked from on each date; see [GrowthDay]. */
    private fun growthDays(
        perPortfolio: List<List<DisplaySnapshot>>,
        totals: List<AggregateRow>
    ): List<GrowthDay> =
        totals.mapIndexed { i, total ->
            val steps = perPortfolio.map { Step(it.getOrNull(i - 1), it[i]) }
            GrowthDay(
                value = total.mv,
                flow = steps.map { it.flow }.sumKnown(),
                valueBeforeFlow = steps.map { it.beforeFlow }.sumKnown(),
                holdsUnits = total.holdsUnits,
                growthValue = total.growthValue,
                funding = Funding(total.isUnpaid, total.isPaidInto)
            )
        }

    /** One portfolio's move from one day to the next. */
    private class Step(
        prev: DisplaySnapshot?,
        curr: DisplaySnapshot
    ) {
        /** The sums are not known from the first flow that is not, and the flows after it are. */
        val flow: BigDecimal? = (if (prev == null) null else curr.contrib minusKnown prev.contrib) ?: curr.flowOnDay

        /** What it held before the flow. */
        val beforeFlow: BigDecimal? =
            when {
                curr.beforeFlow != null || flow?.signum() == 0 -> curr.beforeFlow ?: curr.growthValue
                prev?.mv?.signum() == 0 -> BigDecimal.ZERO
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
            marketValue = row.marketValue?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            netContributions = periodContrib?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            lifetimeContributions = row.contrib?.setScale(MONEY_SCALE, RoundingMode.HALF_UP),
            investmentGain = investmentGain?.setScale(MONEY_SCALE, RoundingMode.HALF_UP)
        )
    }

    private fun AggregatedPerformanceDataPoint.withoutMoney() =
        copy(netContributions = null, lifetimeContributions = null, investmentGain = null)

    /**
     * Pool per-portfolio investor cash flows over the window into a single
     * `PeriodicCashFlows` and solve for XIRR via the shared `IrrCalculator`.
     *
     * Sign convention is investor-POV:
     *   - At series[0] (window start): −marketValue (capital invested).
     *   - Between snapshots: −Δ netContributions (deposit = money out of wallet).
     *   - At series[last] (window end): +marketValue (capital realised).
     *
     * Inputs are in the display currency, so all flows
     * land in a single denomination. `IrrCalculator` does not annualise a window
     * under a year, and gives null when the flows have no return.
     * Null too when what was held at either end, or paid in between, is not known.
     */
    private fun xirr(perPortfolioDays: List<List<DisplaySnapshot>>): BigDecimal? {
        val flows = perPortfolioDays.flatMap(::investorFlows)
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
        /** What growth measures: [marketValue] without the holdings it leaves out. */
        val mv: BigDecimal?,
        val marketValue: BigDecimal?,
        val contrib: BigDecimal?,
        val beforeFlow: BigDecimal?,
        val flowOnDay: BigDecimal?,
        val holdsUnits: Boolean,
        val growthValue: BigDecimal?,
        val isUnpaid: Boolean,
        val isPaidInto: Boolean,
        val leftOutHeld: Set<String>
    )

    private data class AggregateRow(
        val mv: BigDecimal?,
        val marketValue: BigDecimal?,
        val contrib: BigDecimal?,
        val holdsUnits: Boolean,
        val growthValue: BigDecimal?,
        val isUnpaid: Boolean,
        val isPaidInto: Boolean,
        val leftOutHeld: Set<String>
    )

    private companion object {
        const val GROWTH_OF_1000_SCALE = 4
        const val AGGREGATE_RETURN_SCALE = 8
        const val XIRR_SCALE = 6
        const val MONEY_SCALE = 2
    }
}