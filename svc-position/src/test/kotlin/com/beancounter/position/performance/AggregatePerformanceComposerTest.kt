package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.model.Portfolio
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.IrrCalculator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** The composite over portfolios that stand empty, or are lost, for part of the window. */
class AggregatePerformanceComposerTest {
    private val composer = AggregatePerformanceComposer(IrrCalculator(dateUtils = DateUtils()))

    /** One day of a portfolio: what 1000 grew to, its value if known, and what had been paid in. */
    private data class Day(
        val growth: String?,
        val value: String?,
        val contributed: String,
        val beforeFlow: String? = null,
        val holdsUnits: Boolean = false,
        val flow: String = "0"
    )

    private fun composite(vararg portfolios: List<Day>): List<Double?> =
        composed(*portfolios).series.map { it.growthOf1000?.toDouble() }

    private fun composed(vararg portfolios: List<Day>): AggregatedPerformanceData {
        val perPortfolio =
            portfolios.mapIndexed { index, days ->
                Portfolio("P$index", currency = USD, base = USD) to
                    PerformanceData(
                        USD,
                        days.mapIndexed { offset, day ->
                            PerformanceDataPoint(
                                date = LocalDate.of(2024, 1, 1).plusDays(offset.toLong()),
                                growthOf1000 = day.growth?.let(::BigDecimal),
                                marketValue = day.value?.let(::BigDecimal),
                                netContributions = BigDecimal(day.contributed),
                                cumulativeReturn = BigDecimal.ZERO,
                                cumulativeDividends = BigDecimal.ZERO,
                                valueBeforeFlow = day.beforeFlow?.let(::BigDecimal),
                                holdsUnits = day.holdsUnits,
                                flowOnDay = BigDecimal(day.flow)
                            )
                        }
                    )
            }
        return composer
            .compose(perPortfolio, USD)
            .data
    }

    @Test
    fun `should start growth at the close of the first day, also when money moved on it`() {
        // 255 held at that day's prices, 300 paid in, 510 at its close; the other portfolio held 445 all along.
        val dealt = listOf(Day("918.92", "510", "600", beforeFlow = "255", holdsUnits = true, flow = "300"))
        val held = listOf(Day("1000", "445", "400", holdsUnits = true))

        assertThat(composite(dealt, held)).containsExactly(1000.0)
    }

    private val emptyForADay =
        listOf(
            Day("1000", "1000", "1000"),
            Day("1500", "0", "-500"),
            Day("1500", "2000", "1500"),
            Day("1650", "2200", "1500")
        )

    @Test
    fun `should carry the composite while every portfolio is empty`() {
        assertThat(composite(emptyForADay)).containsExactly(1000.0, 1500.0, 1500.0, 1650.0)
    }

    @Test
    fun `should measure the first money from the close of its day whatever another portfolio earned on it`() {
        val paidIn = listOf(Day("1000", "0", "0"), Day("1000", "900", "1000"), Day("1100", "990", "1000"))
        // Bought one currency with another it did not hold: worth 10 together by the close.
        val exchanged = listOf(Day("1000", "0", "0"), Day("1000", "10", "0", beforeFlow = "0"), Day("1000", "10", "0"))

        assertThat(composite(paidIn, exchanged)).containsExactly(1000.0, 1000.0, 1098.9011)
    }

    @Test
    fun `should follow the invested portfolios while another is empty`() {
        val steady =
            listOf(
                Day("1000", "1000", "1000"),
                Day("1000", "1000", "1000"),
                Day("1200", "1200", "1000"),
                Day("1200", "1200", "1000")
            )

        // +25%; then only the steady one is invested, +20%; then +200 on 3,200.
        assertThat(composite(emptyForADay, steady)).containsExactly(1000.0, 1250.0, 1500.0, 1593.75)
    }

    @Test
    fun `should measure new money in a portfolio that once lost everything`() {
        val lost =
            listOf(Day("1000", "100", "100"), Day("0", "0", "100"), Day("0", "900", "1000"), Day("0", "990", "1000"))
        val steady = List(4) { Day("1000", "900", "900") }

        // 1,000 falls to 900; the new 900 then gains a tenth beside 900 that does not move.
        assertThat(composite(lost, steady)).containsExactly(1000.0, 900.0, 900.0, 945.0)
    }

    @Test
    fun `should measure money paid into an empty portfolio from the close of that day`() {
        val bought = listOf(Day("1000", "0", "0"), Day("1000", "900", "1000"), Day("1100", "990", "1000"))

        assertThat(composite(bought)).containsExactly(1000.0, 1000.0, 1100.0)
        assertThat(composite(bought, bought)).containsExactly(1000.0, 1000.0, 1100.0)
    }

    @Test
    fun `should take cash moved between the portfolios for no flow at all`() {
        // The funding portfolio pays 10,030 for shares worth 10,000 in the other: 30 lost on 21,000.
        val investments = listOf(Day("1000", "1000", "1000"), Day("997.28", "11000", "11030", beforeFlow = "1000"))
        val funding = listOf(Day("1000", "20000", "20000"), Day("1000", "9970", "9970", beforeFlow = "20000"))

        assertThat(composite(investments, funding).last()).isCloseTo(998.571, within(0.001))
    }

    @Test
    fun `should count an overdrawn portfolio against the others`() {
        // 1,000 beside a debt of 200: 800 of the owner's money. It gains 80, so a tenth.
        val invested = listOf(Day("1000", "1000", "1000"), Day("1080", "1080", "1000"))
        val overdrawn = List(2) { Day(null, "-200", "-200") }

        assertThat(composite(invested, overdrawn)).containsExactly(1000.0, 1100.0)
    }

    @Test
    fun `should have no composite from the day the portfolios together are worth less than nothing`() {
        val invested = List(3) { Day("1000", "100", "100") }
        val overdrawn = listOf(Day("1000", "50", "50"), Day(null, "-200", "50"), Day(null, "500", "50"))

        assertThat(composite(invested, overdrawn)).containsExactly(1000.0, null, null)
    }

    @Test
    fun `should keep the composite when all are emptied after one of them was overdrawn`() {
        // 1,100 falls to 950, then the owner clears the debt of 50 and takes the 1,000 out.
        val invested = listOf(Day("1000", "1000", "1000"), Day("1000", "1000", "1000"), Day("1000", "0", "0"))
        val overdrawn = listOf(Day("1000", "100", "100"), Day(null, "-50", "100"), Day(null, "0", "150"))

        assertThat(composite(invested, overdrawn)).containsExactly(1000.0, 863.6364, 863.6364)
    }

    @Test
    fun `should start the composite when the money for a first purchase arrives`() {
        val paidLater =
            listOf(
                Day(null, "0", "0", holdsUnits = true),
                Day(null, "3", "0", holdsUnits = true),
                Day("1000", "103", "100", beforeFlow = "3", holdsUnits = true),
                Day("1030", "106.09", "100", holdsUnits = true)
            )

        assertThat(composite(paidLater)).containsExactly(null, null, 1000.0, 1030.0)
    }

    @Test
    fun `should have no composite while everything held adds up to nothing`() {
        assertThat(composite(List(2) { Day(null, "0", "0", holdsUnits = true) })).containsExactly(null, null)
    }

    @Test
    fun `should not know the total on a day one of the portfolios is not known`() {
        val steady = listOf(Day("1000", "1000", "1000"), Day("1000", "1000", "1000"), Day("1200", "1200", "1000"))
        val unpriced = listOf(Day("1000", "1000", "1000"), Day(null, null, "1000"), Day("1200", "1200", "1000"))

        val series = composed(steady, unpriced).series

        assertThat(series.map { it.growthOf1000?.toDouble() }).containsExactly(1000.0, null, 1200.0)
        assertThat(series[1].marketValue).isNull()
        assertThat(series[1].investmentGain).isNull()
        assertThat(series[1].netContributions).isEqualByComparingTo("0")
        assertThat(series[2].investmentGain).isEqualByComparingTo("400")
    }

    @Test
    fun `should measure gain and growth from the first day the total is known`() {
        val unpriced = listOf(Day(null, null, "1000"), Day("1000", "2000", "1500"), Day("1100", "2200", "1500"))

        val composed = composed(unpriced)

        assertThat(composed.series.map { it.growthOf1000?.toDouble() }).containsExactly(null, 1000.0, 1100.0)
        assertThat(composed.series.map { it.investmentGain?.toDouble() }).containsExactly(null, 0.0, 200.0)
        // What was held when the window opened is not known, so neither is the yearly return on it.
        assertThat(composed.xirr).isNull()
    }
}