package com.beancounter.position.irr

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.data.Offset
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class TwrCalculatorTest {
    private val calculator = TwrCalculator()

    @Test
    fun `empty snapshots returns zero`() {
        val result = calculator.calculate(emptyList())
        assertThat(result).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `single snapshot returns zero`() {
        val snapshots =
            listOf(
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 1),
                    marketValue = BigDecimal("10000")
                )
            )
        val result = calculator.calculate(snapshots)
        assertThat(result).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `simple growth without cash flows`() {
        // Portfolio grows from 10,000 to 11,000 = 10% return
        val snapshots =
            listOf(
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 1),
                    marketValue = BigDecimal("10000")
                ),
                ValuationSnapshot(
                    date = LocalDate.of(2024, 2, 1),
                    marketValue = BigDecimal("11000")
                )
            )
        val result = calculator.calculate(snapshots)
        assertThat(result?.toDouble()).isCloseTo(0.10, Offset.offset(0.0001))
    }

    @Test
    fun `deposit does not inflate TWR`() {
        // Day 0: Value = 10,000
        // Day 15: Deposit 5,000. Value before deposit grew to 10,500 (5% growth).
        //         Value after deposit = 15,500. We record marketValue=15,500, CF=5,000.
        // Day 30: Value = 17,050 (10% growth on 15,500)
        //
        // Sub-period 1: (15,500 - 5,000) / 10,000 = 1.05 (5%)
        // Sub-period 2: 17,050 / 15,500 = 1.10 (10%)
        // TWR = 1.05 * 1.10 - 1 = 0.155 (15.5%)
        val snapshots =
            listOf(
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 1),
                    marketValue = BigDecimal("10000")
                ),
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 15),
                    marketValue = BigDecimal("15500"),
                    externalCashFlow = BigDecimal("5000")
                ),
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 30),
                    marketValue = BigDecimal("17050")
                )
            )
        val result = calculator.calculate(snapshots)
        assertThat(result?.toDouble()).isCloseTo(0.155, Offset.offset(0.0001))
    }

    @Test
    fun `withdrawal does not deflate TWR`() {
        // Day 0: Value = 20,000
        // Day 15: Withdrawal 5,000. Value before withdrawal grew to 21,000 (5% growth).
        //         Value after withdrawal = 16,000. Record marketValue=16,000, CF=-5,000.
        // Day 30: Value = 17,600 (10% growth on 16,000)
        //
        // Sub-period 1: (16,000 - (-5,000)) / 20,000 = 21,000/20,000 = 1.05 (5%)
        // Sub-period 2: 17,600 / 16,000 = 1.10 (10%)
        // TWR = 1.05 * 1.10 - 1 = 0.155 (15.5%)
        val snapshots =
            listOf(
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 1),
                    marketValue = BigDecimal("20000")
                ),
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 15),
                    marketValue = BigDecimal("16000"),
                    externalCashFlow = BigDecimal("-5000")
                ),
                ValuationSnapshot(
                    date = LocalDate.of(2024, 1, 30),
                    marketValue = BigDecimal("17600")
                )
            )
        val result = calculator.calculate(snapshots)
        assertThat(result?.toDouble()).isCloseTo(0.155, Offset.offset(0.0001))
    }

    @Test
    fun `deposit and withdrawal yield same TWR for same growth rates`() {
        // Both scenarios have 5% growth then 10% growth = TWR of 15.5%
        val depositSnapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("10000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 15), BigDecimal("15500"), BigDecimal("5000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 30), BigDecimal("17050"))
            )
        val withdrawalSnapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("20000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 15), BigDecimal("16000"), BigDecimal("-5000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 30), BigDecimal("17600"))
            )

        val depositTwr = calculator.calculate(depositSnapshots)
        val withdrawalTwr = calculator.calculate(withdrawalSnapshots)
        assertThat(depositTwr?.toDouble()).isCloseTo(withdrawalTwr!!.toDouble(), Offset.offset(0.0001))
    }

    @Test
    fun `multiple cash flows chain correctly`() {
        // Three sub-periods: 5%, -2%, 8%
        // TWR = 1.05 * 0.98 * 1.08 - 1 = 0.11132 (11.132%)
        //
        // Day 0: Value = 10,000
        // Day 10: Deposit 3,000. Value before = 10,500 (5%). After = 13,500. CF=3,000.
        // Day 20: Withdrawal 2,000. Value before = 13,230 (-2% of 13,500). After = 11,230. CF=-2,000.
        // Day 30: Value = 12,128.40 (8% of 11,230)
        val snapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("10000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 10), BigDecimal("13500"), BigDecimal("3000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 20), BigDecimal("11230"), BigDecimal("-2000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 30), BigDecimal("12128.40"))
            )
        val result = calculator.calculate(snapshots)
        val expected = 1.05 * 0.98 * 1.08 - 1.0 // = 0.11132
        assertThat(result?.toDouble()).isCloseTo(expected, Offset.offset(0.001))
    }

    @Test
    fun `portfolio with loss`() {
        // Portfolio drops from 10,000 to 8,000 = -20% return
        val snapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("10000")),
                ValuationSnapshot(LocalDate.of(2024, 2, 1), BigDecimal("8000"))
            )
        val result = calculator.calculate(snapshots)
        assertThat(result?.toDouble()).isCloseTo(-0.20, Offset.offset(0.0001))
    }

    @Test
    fun `zero starting value skips first sub-period`() {
        // Day 0: Value = 0 (empty portfolio)
        // Day 1: Deposit 10,000. Value = 10,000. CF=10,000.
        // Day 30: Value = 10,500 (5% growth)
        //
        // First sub-period: (10,000 - 10,000) / 0 — start is 0, skip.
        // Second sub-period: 10,500 / 10,000 = 1.05 (5%)
        // TWR = 5%
        val snapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal.ZERO),
                ValuationSnapshot(LocalDate.of(2024, 1, 2), BigDecimal("10000"), BigDecimal("10000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 30), BigDecimal("10500"))
            )
        val result = calculator.calculate(snapshots)
        assertThat(result?.toDouble()).isCloseTo(0.05, Offset.offset(0.0001))
    }

    @Test
    fun `growthOf1000 series is computed correctly`() {
        // 10% growth then 5% growth
        // Growth of 1000: 1000, 1100, 1155
        val snapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("10000")),
                ValuationSnapshot(LocalDate.of(2024, 2, 1), BigDecimal("11000")),
                ValuationSnapshot(LocalDate.of(2024, 3, 1), BigDecimal("11550"))
            )
        val series = calculator.calculateSeries(snapshots)
        assertThat(series).hasSize(3)
        assertThat(series[0]?.toDouble()).isCloseTo(1000.0, Offset.offset(0.01))
        assertThat(series[1]?.toDouble()).isCloseTo(1100.0, Offset.offset(0.01))
        assertThat(series[2]?.toDouble()).isCloseTo(1155.0, Offset.offset(0.01))
    }

    @Test
    fun `growthOf1000 with deposit mid-period`() {
        // 5% growth, then deposit, then 10% growth
        // Growth of 1000: 1000, 1050, 1155
        val snapshots =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("10000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 15), BigDecimal("15500"), BigDecimal("5000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 30), BigDecimal("17050"))
            )
        val series = calculator.calculateSeries(snapshots)
        assertThat(series).hasSize(3)
        assertThat(series[0]?.toDouble()).isCloseTo(1000.0, Offset.offset(0.01))
        assertThat(series[1]?.toDouble()).isCloseTo(1050.0, Offset.offset(0.01))
        assertThat(series[2]?.toDouble()).isCloseTo(1155.0, Offset.offset(0.01))
    }

    /** The growth series of one snapshot a day, each given as its market value and external flow. */
    private fun growth(vararg days: Pair<String, String>): List<Double?> = growth(snapshots(*days))

    private fun growth(days: List<ValuationSnapshot>): List<Double?> =
        calculator.calculateSeries(days).map { it?.toDouble() }

    private fun snapshots(vararg days: Pair<String, String>) =
        days.mapIndexed { day, (value, flow) ->
            ValuationSnapshot(LocalDate.of(2024, 1, 1).plusDays(day.toLong()), BigDecimal(value), BigDecimal(flow))
        }

    @Test
    fun `should carry growth across a spell with nothing invested`() {
        // 1000 grows to 1500 and is withdrawn; the portfolio stands empty; 2000 comes in and grows a tenth.
        val days =
            arrayOf(
                "1000" to "0",
                "0" to "-1500",
                "0" to "0",
                "2000" to "2000",
                "2200" to "0"
            )

        assertThat(growth(*days)).containsExactly(1000.0, 1500.0, 1500.0, 1500.0, 1650.0)
        assertThat(calculator.calculate(snapshots(*days))).isEqualByComparingTo("0.65")
    }

    @Test
    fun `should measure money paid into an empty portfolio from the close of that day`() {
        assertThat(growth("0" to "0", "900" to "1000", "990" to "0")).containsExactly(1000.0, 1000.0, 1100.0)
    }

    @Test
    fun `should start at the close of the first day whose value is known, also when money moved on it`() {
        // 300 is bought on a day without a price; a year later 300 more, when both are worth 510.
        val held = ValuationSnapshot(LocalDate.of(2024, 1, 1), null, BigDecimal("300"), true, BigDecimal.ZERO)
        val more =
            ValuationSnapshot(LocalDate.of(2025, 1, 1), BigDecimal("510"), BigDecimal("300"), true, BigDecimal("255"))

        listOf(listOf(held, more), listOf(more)).forEach { days ->
            assertThat(growth(days).last()).isEqualTo(1000.0)
        }
    }

    @Test
    fun `should start at the close of the first known day when no money moved on it`() {
        // 400 of its income was taken back that day; what came before it is not known.
        val start = snapshots("40000" to "0")[0].copy(valueBeforeFlow = BigDecimal("40400"))

        assertThat(growth(listOf(start))).containsExactly(1000.0)
    }

    @Test
    fun `should start at the close of the first day whose value is known, never at an older price`() {
        // Money moves on a day without a price, when what is held had one before; the next day has its own.
        val unpriced =
            ValuationSnapshot(
                LocalDate.of(2024, 1, 2),
                null,
                BigDecimal("100"),
                holdsUnits = true,
                valueBeforeFlow = BigDecimal("500"),
                growthValue = BigDecimal("600")
            )
        val known = ValuationSnapshot(LocalDate.of(2024, 1, 3), BigDecimal("660"), holdsUnits = true)
        val later = ValuationSnapshot(LocalDate.of(2024, 1, 4), BigDecimal("726"), holdsUnits = true)

        assertThat(growth(listOf(unpriced, known, later))).containsExactly(null, 1000.0, 1100.0)
    }

    @Test
    fun `should wait for money on a day without a price as on any other`() {
        // Shares bought with borrowed money: 0 before, 150 above the debt later, and then 100 comes in.
        val held =
            ValuationSnapshot(LocalDate.of(2024, 1, 2), null, holdsUnits = true, valueBeforeFlow = BigDecimal.ZERO)
        val priced = ValuationSnapshot(LocalDate.of(2024, 1, 3), BigDecimal("150"), holdsUnits = true)
        val paid = priced.copy(LocalDate.of(2024, 1, 4), BigDecimal("250"), BigDecimal("100"))
        val unpaid = listOf(held, priced).map { it.copy(funding = Funding(isUnpaid = true)) }

        assertThat(growth(unpaid + paid)).containsExactly(null, null, 1000.0)
        assertThat(growth(snapshots("0" to "0") + held + priced + paid)).containsExactly(1000.0, null, null, 1000.0)
    }

    @Test
    fun `should start growth when the money for a first purchase arrives`() {
        // Shares bought for 100, paid for two days later, when they are worth 103.
        val unpaid =
            snapshots("0" to "0", "3" to "0", "103" to "100", "106.09" to "0").map { it.copy(holdsUnits = true) }

        assertThat(growth(unpaid)).containsExactly(null, null, 1000.0, 1030.0)
        assertThat(calculator.calculate(unpaid)).isEqualByComparingTo("0.03")
    }

    @Test
    fun `should go on from what it grew to when a purchase after all was taken out is paid for later`() {
        val days =
            snapshots(
                "1000" to "0",
                "1500" to "0",
                "0" to "-1500",
                "0" to "0",
                "3" to "0",
                "103" to "100",
                "106.09" to "0"
            ).mapIndexed { day, snapshot -> snapshot.copy(holdsUnits = day != 2) }

        assertThat(growth(days)).containsExactly(1000.0, 1500.0, 1500.0, null, null, 1500.0, 1545.0)
    }

    @Test
    fun `should not count what shares did before they were paid for`() {
        listOf("-3" to "97", "4" to "104").forEach { (before, close) ->
            val days = snapshots("0" to "0", "2" to "0", close to "100").map { it.copy(holdsUnits = true) }
            val paid = days.last().copy(valueBeforeFlow = BigDecimal(before))

            assertThat(growth(days.dropLast(1) + paid)).containsExactly(null, null, 1000.0)
            // The chart has no date between the empty day and the one the money comes in.
            assertThat(growth(listOf(days[0].copy(holdsUnits = false), paid))).containsExactly(1000.0, 1000.0)
        }
    }

    @Test
    fun `should not start growth without money coming in`() {
        val never = snapshots("0" to "0", "3" to "0", "6" to "0").map { it.copy(holdsUnits = true) }

        assertThat(growth(never)).containsExactly(null, null, null)
        assertThat(calculator.calculate(never)).isNull()
    }

    @Test
    fun `should not grow from nothing without money put in`() {
        val nothing = snapshots("0" to "0")[0].copy(valueBeforeFlow = BigDecimal.ZERO)
        val dividend = snapshots("100" to "0", "150" to "0")

        assertThat(growth("0" to "0", "100" to "0", "150" to "0")).containsExactly(1000.0, null, null)
        // Paid on the first day of all, and drawn at once.
        assertThat(growth(listOf(dividend[0].copy(valueBeforeFlow = BigDecimal.ZERO), dividend[1])))
            .containsExactly(null, null)
        // Paid between two days of the chart, before the money of the second: growth starts with that.
        val paidSince = snapshots("9600" to "9000")[0].copy(valueBeforeFlow = BigDecimal("600"))
        assertThat(growth(listOf(nothing, paidSince))).containsExactly(1000.0, 1000.0)
        // All of it taken out the day it came: nothing is left that growth would have to explain.
        assertThat(
            growth(listOf(nothing, nothing.copy(externalCashFlow = BigDecimal("-100"))))
        ).containsExactly(1000.0, 1000.0)
        // Money that comes in for shares without a price is put in all the same.
        assertThat(growthWithGaps("0" to "0", null to "100", "150" to "0")).containsExactly(1000.0, null, 1000.0)
    }

    /** 1000 held; that day's flow leaves [close], and what was held is worth [before]. */
    private fun growthAcrossFlow(
        before: String,
        flow: String,
        close: String
    ): Double? {
        val days = snapshots("1000" to "0", close to flow)
        return growth(listOf(days[0], days[1].copy(valueBeforeFlow = BigDecimal(before)))).last()
    }

    @Test
    fun `should charge the cost of a purchase to the money that came in for it too`() {
        // 10,030 comes in and buys shares worth 10,000: 30 lost on 11,030.
        assertThat(growthAcrossFlow("1000", "10030", "11000")).isCloseTo(997.280, Offset.offset(0.001))
        // The shares held rose a tenth first.
        assertThat(growthAcrossFlow("1100", "10030", "11100")).isCloseTo(1097.035, Offset.offset(0.001))
    }

    @Test
    fun `should charge the cost of a sale to what was held before the money left`() {
        // Half of 1,100 is sold for 540 and the money leaves.
        assertThat(growthAcrossFlow("1100", "-540", "550")).isCloseTo(1090.0, Offset.offset(0.001))
    }

    @Test
    fun `should lose everything when what was held is worth nothing before new money comes`() {
        assertThat(growthAcrossFlow("0", "500", "500")).isEqualTo(0.0)
        assertThat(growthAcrossFlow("-10", "500", "490")).isNull()
    }

    @Test
    fun `should have no growth from the day the portfolio is worth less than nothing`() {
        // Overdrawn by 100: a return on a negative stake has no meaning, and nothing after it has a start.
        val overdrawn = arrayOf("1000" to "0", "1200" to "0", "-100" to "-1300", "-50" to "0", "500" to "550")
        val lostMore = arrayOf("1000" to "0", "1200" to "0", "-100" to "0", "400" to "500", "440" to "0")

        assertThat(growth(*overdrawn)).containsExactly(1000.0, 1200.0, null, null, null)
        assertThat(growth(*lostMore)).containsExactly(1000.0, 1200.0, null, null, null)
        assertThat(growth("-100" to "0", "500" to "0")).containsExactly(null, null)
        assertThat(calculator.calculate(snapshots(*overdrawn))).isNull()
    }

    @Test
    fun `should have no growth from money that only repays what was owed`() {
        // A fee of 551.58 on an empty account, given back later.
        assertThat(growthWithGaps("0" to "0", "-551.58" to "-551.58", "0" to "551.58"))
            .containsExactly(1000.0, null, null)
        assertThat(growthWithGaps("-551.58" to "0", null to "551.58", "0" to "0"))
            .containsExactly(null, null, null)
    }

    @Test
    fun `should have no growth while holdings add up to nothing`() {
        // Shares worth 1000 bought from a cash account that shows -1000.
        val days = snapshots("0" to "0", "0" to "0", "100" to "0")
        val bought = listOf(days[0], days[1].copy(holdsUnits = true), days[2].copy(holdsUnits = true))

        assertThat(growth(bought)).containsExactly(1000.0, null, null)
    }

    @Test
    fun `should lose everything when the price of all that is held falls to nothing`() {
        val held = snapshots("1000" to "0", "0" to "0", "0" to "0", "500" to "500").map { it.copy(holdsUnits = true) }

        assertThat(growth(held)).containsExactly(1000.0, 0.0, 0.0, 0.0)
    }

    @Test
    fun `should start growth when shares fell between two valuations before they were paid for`() {
        // Bought and paid for since the last valuation, when nothing was held: worth 97 of the 100 paid.
        val days = snapshots("0" to "0", "97" to "100", "106.7" to "0")
        val paid = days[1].copy(holdsUnits = true, valueBeforeFlow = BigDecimal("-3"))

        assertThat(growth(listOf(days[0], paid, days[2]))).containsExactly(1000.0, 1000.0, 1100.0)
    }

    @Test
    fun `should stay at nothing after a total loss`() {
        val days = arrayOf("1000" to "0", "0" to "0", "500" to "500", "600" to "0")

        assertThat(growth(*days)).containsExactly(1000.0, 0.0, 0.0, 0.0)
        assertThat(calculator.calculate(snapshots(*days))).isEqualByComparingTo("-1")
    }

    /** One snapshot a day; a null value is not known. */
    private fun growthWithGaps(vararg days: Pair<String?, String>) =
        growth(
            days.mapIndexed { day, (value, flow) ->
                ValuationSnapshot(
                    LocalDate.of(2024, 1, 1).plusDays(day.toLong()),
                    value?.let(::BigDecimal),
                    BigDecimal(flow)
                )
            }
        )

    @Test
    fun `should show no growth on a day whose value is not known and pick it up on the next`() {
        assertThat(growthWithGaps("1000" to "0", null to "0", "1200" to "0")).containsExactly(1000.0, null, 1200.0)
    }

    @Test
    fun `should start growth on the first day whose value is known`() {
        assertThat(growthWithGaps(null to "500", null to "0", "900" to "0", "990" to "0"))
            .containsExactly(null, null, 1000.0, 1100.0)
    }

    @Test
    fun `should count money that moved on a day whose value is not known from the day before it`() {
        // 1,000 comes in beside 1,000, and the two are worth 2,200 when next known.
        assertThat(growthWithGaps("1000" to "0", null to "1000", "2200" to "0")).containsExactly(1000.0, null, 1100.0)
        // 500 leaves, and what stays is worth 600.
        assertThat(growthWithGaps("1000" to "0", null to "-500", "600" to "0")).containsExactly(1000.0, null, 1100.0)
        // The first money of all grows from the first close that is known.
        assertThat(growthWithGaps("0" to "0", null to "1000", "1100" to "0", "1210" to "0"))
            .containsExactly(1000.0, null, 1000.0, 1100.0)
    }

    @Test
    fun `should have no growth once money moved whose amount is not known`() {
        val days =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("1000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 2), BigDecimal("2000"), null),
                ValuationSnapshot(LocalDate.of(2024, 1, 3), BigDecimal("2200"))
            )

        assertThat(growth(days)).containsExactly(1000.0, null, null)
    }

    @Test
    fun `should link growth to the value before a flow when only the value after it is not known`() {
        // The 1,000 held is worth 1,100 when 900 comes in; together they are worth 2,200 when next known.
        val days =
            listOf(
                ValuationSnapshot(LocalDate.of(2024, 1, 1), BigDecimal("1000")),
                ValuationSnapshot(LocalDate.of(2024, 1, 2), null, BigDecimal("900"), true, BigDecimal("1100")),
                ValuationSnapshot(LocalDate.of(2024, 1, 3), BigDecimal("2200"))
            )

        assertThat(growth(days)).containsExactly(1000.0, null, 1210.0)
    }
}