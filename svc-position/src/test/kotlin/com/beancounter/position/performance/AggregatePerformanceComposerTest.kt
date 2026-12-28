package com.beancounter.position.performance

import com.beancounter.common.contracts.PerformanceData
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.model.Portfolio
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.IrrCalculator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** The composite over portfolios that stand empty, or are lost, for part of the window. */
class AggregatePerformanceComposerTest {
    private val composer = AggregatePerformanceComposer(IrrCalculator(dateUtils = DateUtils()))

    /** One day of a portfolio: what 1000 grew to, its value, and what had been paid in. */
    private data class Day(
        val growth: String,
        val value: String,
        val contributed: String
    )

    private fun composite(vararg portfolios: List<Day>): List<Double> {
        val perPortfolio =
            portfolios.mapIndexed { index, days ->
                Portfolio("P$index", currency = USD, base = USD) to
                    PerformanceData(
                        USD,
                        days.mapIndexed { day, it ->
                            PerformanceDataPoint(
                                date = LocalDate.of(2024, 1, 1).plusDays(day.toLong()),
                                growthOf1000 = BigDecimal(it.growth),
                                marketValue = BigDecimal(it.value),
                                netContributions = BigDecimal(it.contributed),
                                cumulativeReturn = BigDecimal.ZERO,
                                cumulativeDividends = BigDecimal.ZERO
                            )
                        }
                    )
            }
        return composer
            .compose(perPortfolio, USD, mapOf("USD" to BigDecimal.ONE))
            .data.series
            .map { it.growthOf1000.toDouble() }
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
        val lost = listOf(Day("1000", "100", "100"), Day("0", "0", "100"), Day("0", "900", "1000"), Day("0", "990", "1000"))
        val steady = List(4) { Day("1000", "900", "900") }

        // 1,000 falls to 900; the new 900 then gains a tenth beside 900 that does not move.
        assertThat(composite(lost, steady)).containsExactly(1000.0, 900.0, 900.0, 945.0)
    }
}
