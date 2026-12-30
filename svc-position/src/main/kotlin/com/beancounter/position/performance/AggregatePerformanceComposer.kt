package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.AggregatedPerformanceDataPoint
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.Currency
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.utils.minusKnown
import com.beancounter.position.irr.GROWTH_BASE
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.performance.cache.CachedSnapshot
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * The answer of a chart of several portfolios, all in the display currency; see [ComposedChart]. No IO.
 *
 * Period-relative metrics (`netContributions`, `cumulativeDividends`,
 * `cumulativeIncome`, `investmentGain`) are baselined against the first point, so
 * `series[0]` reports zero for them.
 */
@Component
class AggregatePerformanceComposer(
    private val irrCalculator: IrrCalculator
) {
    /** See [ComposedChart]. */
    fun compose(
        perRun: List<ChartRun>,
        displayCurrency: Currency,
        isShown: (LocalDate) -> Boolean
    ): AggregatedPerformanceResponse {
        val chart = ComposedChart(perRun, isSinceStart = true, isShown)
        return AggregatedPerformanceResponse(
            AggregatedPerformanceData(
                currency = displayCurrency,
                series = chart.days.map(::toPoint),
                xirr = xirr(chart.measuredAtEnd),
                leftOut = chart.leftOut,
                incomeLeftOut = chart.incomeLeftOut
            )
        )
    }

    private fun toPoint(day: ComposedDay) =
        AggregatedPerformanceDataPoint(
            date = day.date,
            growthOf1000 = day.growth?.multiply(GROWTH_BASE)?.setScale(GROWTH_OF_1000_SCALE, RoundingMode.HALF_UP),
            cumulativeReturn = day.growth?.subtract(BigDecimal.ONE)?.setScale(RETURN_SCALE, RoundingMode.HALF_UP),
            marketValue = day.marketValue.inCents(),
            netContributions = day.paidInSinceStart.inCents(),
            lifetimeContributions = day.paidIn.inCents(),
            cumulativeDividends = day.dividends.inCents(),
            cumulativeIncome = day.income.inCents(),
            investmentGain = day.gain.inCents()
        )

    private fun BigDecimal?.inCents() = this?.setScale(MONEY_SCALE, RoundingMode.HALF_UP)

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
    private fun xirr(perPortfolioDays: List<List<CachedSnapshot>>): BigDecimal? {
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
    private fun investorFlows(snaps: List<CachedSnapshot>): List<Pair<LocalDate, BigDecimal?>> {
        val opening = snaps.first()
        val closing = snaps.last()
        val paidIn =
            snaps.zipWithNext { from, to ->
                to.valuationDate to
                    (from.netContributions minusKnown to.netContributions)
            }
        return listOf(opening.valuationDate to opening.measuredValue?.max(BigDecimal.ZERO)?.negate()) +
            paidIn +
            (closing.valuationDate to closing.measuredValue?.max(BigDecimal.ZERO))
    }

    private companion object {
        const val GROWTH_OF_1000_SCALE = 4
        const val RETURN_SCALE = 8
        const val XIRR_SCALE = 6
        const val MONEY_SCALE = 2
    }
}