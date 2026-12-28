package com.beancounter.position.irr

import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.utils.DateUtils
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * Which cash flows have a return, and which one it is.
 */
class IrrCalculatorEdgeCaseTest {
    private val irrCalculator = IrrCalculator(dateUtils = DateUtils())
    private val start = LocalDate.of(2020, 1, 1)
    private val end = LocalDate.of(2023, 1, 1)

    private fun flows(vararg amounts: Pair<Double, LocalDate>): PeriodicCashFlows {
        val periodic = PeriodicCashFlows()
        periodic.cashFlows.addAll(amounts.map { CashFlow(it.first, it.second) })
        return periodic
    }

    private fun daysLater(days: Long) = start.plusDays(days)

    @Test
    fun `should have no return without cash flows`() {
        assertThat(irrCalculator.calculate(flows())).isNull()
    }

    @Test
    fun `should have no return when every cash flow is zero`() {
        assertThat(irrCalculator.calculate(flows(0.0 to start, 0.0 to end))).isNull()
    }

    @Test
    fun `should have no return when no money went in`() {
        assertThat(irrCalculator.calculate(flows(1000.0 to start, 500.0 to end))).isNull()
        assertThat(irrCalculator.calculate(flows(0.0 to start, 500.0 to end))).isNull()
        assertThat(irrCalculator.calculate(flows(500.0 to end))).isNull()
    }

    @Test
    fun `should report a total loss when nothing ever came back`() {
        assertThat(irrCalculator.calculate(flows(-1000.0 to start))).isEqualTo(-1.0)
        assertThat(irrCalculator.calculate(flows(-1000.0 to start, 0.0 to end))).isEqualTo(-1.0)
        assertThat(irrCalculator.calculate(flows(-1000.0 to start, -500.0 to daysLater(30)))).isEqualTo(-1.0)
    }

    @Test
    fun `should have no return when one day's flows net away every return`() {
        // 0.05 in, then 30 in and 30 out on one day: nothing came back after netting it.
        val flows = flows(-0.05 to start, -30.0 to daysLater(60), 30.0 to daysLater(60))

        assertThat(irrCalculator.calculate(flows)).isNull()
    }

    @Test
    fun `should match the published GIPS return for a period under a year`() {
        // GIPS handbook, provision 2.A.12: not annualised.
        val flows =
            flows(
                -1_000_000.0 to LocalDate.of(2020, 9, 1),
                -75_000.0 to LocalDate.of(2020, 9, 10),
                1_100_000.0 to LocalDate.of(2020, 9, 30)
            )

        assertThat(irrCalculator.calculate(flows)).isCloseTo(0.0238, within(0.00005))
    }

    @Test
    fun `should not annualise a gain made in a day`() {
        assertThat(irrCalculator.calculate(flows(-1.0 to start, 3.0 to daysLater(1)))).isCloseTo(2.0, within(1e-9))
    }

    @Test
    fun `should compare money out with money in when it all moved on one day`() {
        assertThat(irrCalculator.calculate(flows(-1000.0 to start, 1100.0 to start))).isCloseTo(0.1, within(1e-9))
    }

    @Test
    fun `should annualise from the first full year`() {
        val flows = arrayOf(-1000.0 to start, 500.0 to daysLater(200))

        // Up to a year the return is the period's; from 365 days it is a yearly rate, the same on that day.
        assertThat(irrCalculator.calculate(flows(-1000.0 to start, 1100.0 to daysLater(364))))
            .isCloseTo(0.1, within(1e-9))
        assertThat(irrCalculator.calculate(flows(-1000.0 to start, 1100.0 to daysLater(365))))
            .isCloseTo(0.1, within(1e-9))
        assertThat(irrCalculator.calculate(flows(-1000.0 to start, 1210.0 to daysLater(730))))
            .isCloseTo(0.1, within(1e-9))
        assertThat(irrCalculator.calculate(flows(*flows, 500.0 to daysLater(730)))).isCloseTo(0.0, within(1e-9))
    }

    @Test
    fun `should pick the rate on the side of the gain when several fit`() {
        // -1000, +2500, -1540 at yearly steps fits both 10% and 40%. It lost 40 overall but neither is a loss, so the nearer to zero.
        val several = flows(-1000.0 to start, 2500.0 to daysLater(365), -1540.0 to daysLater(730))
        assertThat(irrCalculator.calculate(several)).isCloseTo(0.1, within(1e-9))

        // -1000, +2300, -1200 at yearly steps fits both 50% and -20%. It gained 100.
        val gained = flows(-1000.0 to start, 2300.0 to daysLater(365), -1200.0 to daysLater(730))
        assertThat(irrCalculator.calculate(gained)).isCloseTo(0.5, within(1e-9))
    }

    @Test
    fun `should have no return when no rate fits`() {
        val flows = flows(-1000.0 to start, 1000.0 to daysLater(365), -1000.0 to daysLater(730))

        assertThat(irrCalculator.calculate(flows)).isNull()
    }

    @Test
    fun `should have no return when more went in last and nothing came of it`() {
        val flows =
            flows(-20.0 to start, 7.0 to daysLater(1), 6.0 to daysLater(31), -70.0 to daysLater(121), 0.0 to daysLater(487))

        assertThat(irrCalculator.calculate(flows)).isNull()
    }

    @Test
    fun `should find a return beyond ten times the money a year`() {
        assertThat(irrCalculator.calculate(flows(-1.0 to start, 50.0 to daysLater(365)))).isCloseTo(49.0, within(1e-6))
    }

    @Test
    fun `should solve the rate for a long holding with a sign change`() {
        val irr = irrCalculator.calculate(flows(-1000.0 to start, 1331.0 to end))

        assertThat(irr).isCloseTo(
            0.1,
            org.assertj.core.data.Offset
                .offset(0.001)
        )
    }
}