package com.beancounter.position.performance

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.merged
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.irr.Funding
import com.beancounter.position.irr.GrowthDay
import com.beancounter.position.irr.GrowthRun
import com.beancounter.position.irr.linked
import com.beancounter.position.performance.cache.CachedSnapshot
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What one day of a chart says; an amount is null when it is not known, or there is nothing to tell of it.
 *
 * @param growth what 1 at the start came to
 * @param paidIn what was paid in for what growth measures, since the beginning
 * @param paidInSinceStart the part of [paidIn] since the chart starts
 * @param gain what was earned since the first day whose value is known
 */
internal data class ComposedDay(
    val date: LocalDate,
    val growth: BigDecimal?,
    val marketValue: BigDecimal?,
    val paidIn: BigDecimal?,
    val paidInSinceStart: BigDecimal?,
    val gain: BigDecimal?,
    val dividends: BigDecimal?,
    val income: BigDecimal?
)

/**
 * The chart of one portfolio, or of several together. They need not leave out the same holdings on every day; see
 * [ChartRun]. Growth runs over every date they are valued on; of those [days] has the ones that are [isShown].
 *
 * Growth is chained over sub-periods (GIPS): for each, what the portfolios were worth is added up, before and after
 * the day's flows, and linked as that of one; see [com.beancounter.position.irr.GrowthChain]. Money moved from one of
 * them to another is then no flow at all.
 *
 * @param isSinceStart whether the income lines start with the chart
 */
internal class ComposedChart(
    perRun: List<ChartRun>,
    isSinceStart: Boolean,
    isShown: (LocalDate) -> Boolean
) {
    private val runs = perRun.map { ComposedRun(it.from, it.parts, isSinceStart) }
    private val dates = runs.first().dates
    private val shown: List<Pair<ComposedRun, List<Int>>> =
        if (dates.isEmpty()) {
            emptyList()
        } else {
            val lastDays = runs.drop(1).map { it.first - 1 } + dates.lastIndex
            runs.zip(lastDays) { run, last -> run to (run.first..last).filter { isShown(dates[it]) } }
        }

    val days: List<ComposedDay> =
        if (dates.isEmpty()) {
            emptyList()
        } else {
            val growth = runs.map { run -> GrowthRun(run.first, run.growthDays) }.linked()
            shown.flatMap { (run, days) -> days.map { run.told(it, growth[it]) } }
        }

    val leftOut: List<LeftOut> = shown.flatMap { (run, days) -> run.leftOutOn(days) }.merged()

    val incomeLeftOut: List<LeftOut> =
        if (dates.isEmpty()) emptyList() else runs.last().income.leftOutOn(dates.lastIndex)

    /** Every day of each portfolio without what the end of the chart leaves out; none when that is all there is. */
    val measuredAtEnd: List<List<CachedSnapshot>> =
        runs.last().run { if (tells.isMeasured) perPortfolio else emptyList() }
}

/** What portfolios come to together on every day of a chart, of which the days since [from] count. */
private class ComposedRun(
    from: LocalDate,
    private val parts: List<ChartPart>,
    isSinceStart: Boolean
) {
    val perPortfolio = parts.map { it.days }.filter { it.isNotEmpty() }
    val dates = perPortfolio.firstOrNull().orEmpty().map { it.valuationDate }

    init {
        require(perPortfolio.all { snaps -> snaps.map { it.valuationDate } == dates }) {
            "Portfolios can only be added up on days that each of them is valued"
        }
        require(dates.zipWithNext().all { (day, next) -> day < next }) { "Growth is linked in date order" }
    }

    val first = dates.indexOfFirst { it >= from }

    /** What growth is linked from on each date. */
    val growthDays = perPortfolio.together()
    private val paidIn = sums { it.netContributions }
    private val marketValue = sums { it.marketValue }
    private val firstKnown = growthDays.indexOfFirst { it.value != null }

    val tells =
        ChartDays(
            dates.indices.map { day ->
                val leftOutHeld = perPortfolio.flatMap { it[day].leftOutHeld }.toSet()
                ChartDay(growthDays[day].holdsUnits, leftOutHeld, paidIn[day])
            }
        )
    val income = IncomeLines(parts, tells, isSinceStart)

    fun told(
        day: Int,
        growth: BigDecimal?
    ): ComposedDay {
        val isMoneyTold = tells.tellMoney(day)
        return ComposedDay(
            date = dates[day],
            growth = growth.takeIf { tells.tellGrowth(day) },
            marketValue = marketValue[day],
            paidIn = paidIn[day].takeIf { isMoneyTold },
            paidInSinceStart = (paidIn[day] minusKnown paidIn[0]).takeIf { isMoneyTold },
            gain = gainOn(day).takeIf { isMoneyTold },
            dividends = income.dividends(day),
            income = income.income(day)
        )
    }

    fun leftOutOn(days: List<Int>): List<LeftOut> =
        if (days.isEmpty()) emptyList() else tells.naming(parts.flatMap { it.leftOut }.merged(), days)

    private fun gainOn(day: Int): BigDecimal? =
        if (firstKnown < 0) {
            null
        } else {
            growthDays[day].value minusKnown growthDays[firstKnown].value minusKnown
                (paidIn[day] minusKnown paidIn[firstKnown])
        }

    private fun sums(of: (CachedSnapshot) -> BigDecimal?): List<BigDecimal?> =
        dates.indices.map { day -> perPortfolio.map { of(it[day]) }.sumKnown() }
}

/** These portfolios, valued on the same days, as one. */
internal fun List<List<CachedSnapshot>>.together(): List<GrowthDay> =
    firstOrNull().orEmpty().indices.map { day -> growthDay(map { Step(it.getOrNull(day - 1), it[day]) }) }

/** The portfolios' [steps] to one day, as one. */
private fun growthDay(steps: List<Step>): GrowthDay {
    val onDay = steps.map { it.curr }
    return GrowthDay(
        value = onDay.map { it.measuredValue }.sumKnown(),
        flow = steps.map { it.flow }.sumKnown(),
        valueBeforeFlow = steps.map { it.beforeFlow }.sumKnown(),
        holdsUnits = onDay.any { it.holdsUnits },
        growthValue = onDay.map { it.growthValue }.sumKnown(),
        funding =
            Funding(
                isUnpaid = onDay.any { it.isUnpaid } && onDay.none { !it.isUnpaid && (it.holdsUnits || it.isPaidInto) },
                isPaidInto = onDay.any { it.isPaidInto }
            )
    )
}

/** One portfolio's move from one day to the next. */
private class Step(
    prev: CachedSnapshot?,
    val curr: CachedSnapshot
) {
    /** The sums are not known from the first flow that is not, and the flows after it are. */
    val flow: BigDecimal? =
        (if (prev == null) null else curr.netContributions minusKnown prev.netContributions) ?: curr.externalCashFlow

    /** What it held before the flow. */
    val beforeFlow: BigDecimal? =
        when {
            curr.valueBeforeFlow != null || flow?.signum() == 0 -> curr.valueBeforeFlow ?: curr.growthValue
            prev?.measuredValue?.signum() == 0 -> BigDecimal.ZERO
            else -> curr.growthValue minusKnown flow
        }
}