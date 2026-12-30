package com.beancounter.position.performance

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Currency
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.random.Random

/** A day of a chart is told by what was entered up to it: nothing that comes later changes it. */
class ChartUpToDayTest {
    private val today = DateUtils().date
    private val opened = today.minusMonths(6).withDayOfMonth(10)
    private val portfolio = portfolio("first")
    private val second = portfolio("second")
    private val share = share("SHARE")
    private val fund = share("FUND")
    private val cash =
        Asset(code = "USD", id = "USD", market = Market("CASH", currencyId = USD.code), category = AssetCategory.CASH)

    /** Ten on the first day, and ten per cent more with each month. */
    private val closes = { _: Asset, day: LocalDate ->
        val months = (0L..12).count { !opened.plusMonths(it).isAfter(day) }
        BigDecimal("1.1").pow(months).multiply(BigDecimal.TEN).toPlainString()
    }

    /**
     * Each chart is held against that of the same entries without those after the day. The rule that a balance
     * stated between the trade and the settle date moves the cash of a trade to the settle date does correct
     * an earlier day. No such history is among these: that rule re-dates the entry before a chart ever sees it.
     */
    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24])
    fun `should chart each day by the entries up to it`(seed: Int) {
        val history = history(Random(seed))
        val days = history.map { it.tradeDate }.distinct().sorted()

        days.dropLast(1).forEach { cut ->
            val soFar = history.filter { it.tradeDate <= cut }
            assertSameUpTo(cut, alone(soFar), alone(history), "alone, seed $seed")
            assertSameUpTo(cut, together(soFar), together(history), "together, seed $seed")
        }
    }

    @Test
    fun `should leave the days before a cost is unknown as they were, and link growth across that day`() {
        val restated = opened.plusMonths(2)
        val bought = listOf(trn(TrnType.BUY, fund, "10", "100"), trn(TrnType.BUY, share, "10", "100"))
        val history = bought + trn(TrnType.ADD, share, "10", "0", restated)

        val chart = service(history).calculate(portfolio, 12).data
        val before = service(bought).calculate(portfolio, 12).data

        val eve = { data: LocalDate -> data < restated }
        assertThat(chart.series.filter { eve(it.date) && it.date >= opened }.map { it.netContributions?.toInt() })
            .isNotEmpty
            .containsOnly(200)
        assertThat(chart.leftOut).containsExactly(LeftOut.of(share, LeftOut.Reason.NO_COST))
        // Every price moves alike, so the growth of the fund alone goes on as that of both would have.
        assertThat(chart.series.last().growthOf1000).isEqualByComparingTo(before.series.last().growthOf1000)
        assertThat(chart.series.last().netContributions).isEqualByComparingTo("100")
    }

    @Test
    fun `should keep a holding out while it is held, whatever is restated, and take in the one after it`() {
        val restated = opened.plusMonths(1)
        val emptied = opened.plusMonths(3)
        val history =
            listOf(
                trn(TrnType.BUY, fund, "10", "100"),
                trn(TrnType.BUY, share, "10", "100"),
                trn(TrnType.ADD, share, "10", "0", restated),
                trn(TrnType.BALANCE, share, "30", "0", restated.plusMonths(1)),
                trn(TrnType.SELL, share, "30", "360", emptied),
                trn(TrnType.BUY, share, "10", "150", emptied.plusMonths(1))
            )
        val paidIn = { day: LocalDate ->
            service(history)
                .calculate(portfolio, 12)
                .data.series
                .last { it.date <= day }
                .netContributions
                ?.toInt()
        }

        assertThat(paidIn(restated.minusDays(1))).isEqualTo(200)
        assertThat(paidIn(restated)).isEqualTo(100)
        assertThat(paidIn(restated.plusMonths(1))).isEqualTo(100)
        assertThat(paidIn(emptied)).isEqualTo(100)
        assertThat(paidIn(today)).isEqualTo(250)
    }

    @Test
    fun `should wait while nothing is in the chart, and go on from there`() {
        val restated = opened.plusMonths(2)
        val emptied = opened.plusMonths(3)
        val back = opened.plusMonths(4)
        val history =
            listOf(
                trn(TrnType.BUY, share, "10", "100"),
                trn(TrnType.ADD, share, "10", "0", restated),
                trn(TrnType.SELL, share, "20", "240", emptied),
                trn(TrnType.BUY, fund, "10", "146.41", back)
            )

        val series = service(history).calculate(portfolio, 12).data.series
        val growth = { day: LocalDate -> series.last { it.date <= day }.growthOf1000 }

        assertThat(growth(restated)).isNull()
        assertThat(growth(back)).isEqualByComparingTo(growth(restated.minusDays(1)))
    }

    /** Entries of two portfolios over five months, some of them without a cost and some that take one back. */
    private fun history(random: Random): List<Trn> {
        val trns = mutableListOf<Trn>()
        val units = mutableMapOf<Pair<String, String>, Int>()
        val days = List(random.nextInt(4, 12)) { opened.plusDays(random.nextLong(0, 150)) }.sorted()
        val dealt = mutableSetOf<List<String>>()
        days.forEachIndexed { index, day ->
            val asset = listOf(share, fund).random(random)
            val holder = listOf(portfolio, second).random(random)
            val held = units[holder.id to asset.id] ?: 0
            val some = random.nextInt(1, 20)
            val amount = (random.nextInt(1, 30) * 10).toString()
            val (made, left) =
                when (if (dealt.add(listOf(holder.id, asset.id, "$day"))) random.nextInt(9) else 0) {
                    0 -> {
                        trn(TrnType.DEPOSIT, cash, amount, amount, day) to held
                    }
                    1 -> {
                        trn(TrnType.DIVI, asset, "1", amount, day) to held
                    }
                    2 -> {
                        trn(TrnType.BALANCE, asset, some.toString(), "0", day) to some
                    }
                    3 -> {
                        trn(TrnType.BALANCE, asset, "0", "0", day) to 0
                    }
                    4, 5 -> {
                        sellAll(asset, held, amount, day) to 0
                    }
                    8 -> {
                        // Sold out, and opened anew by what is stated that day.
                        trns.add(sellAll(asset, held, amount, day).copy(id = "trn-$index-out", portfolio = holder))
                        trn(TrnType.BALANCE, asset, some.toString(), "0", day) to some
                    }
                    6 -> {
                        trn(TrnType.ADD, asset, some.toString(), "0", day) to held + some
                    }
                    else -> {
                        trn(TrnType.BUY, asset, some.toString(), amount, day) to held + some
                    }
                }
            units[holder.id to asset.id] = left
            trns.addAll(reversalOf(trns.lastOrNull { it.trnType == TrnType.DIVI }, day, random))
            val rated = if (random.nextInt(6) == 0) made.atUnknownRate() else made
            trns.add(rated.copy(id = "trn-$index", callerRef = CallerRef("", "", "trn-$index"), portfolio = holder))
        }
        return trns
    }

    private fun Trn.atUnknownRate() =
        copy(tradeCurrency = NZD, tradePortfolioRate = BigDecimal.ZERO, tradeBaseRate = BigDecimal.ZERO)

    /** Now and then, a dividend that is taken back on a later day. */
    private fun reversalOf(
        dividend: Trn?,
        day: LocalDate,
        random: Random
    ): List<Trn> =
        if (dividend == null || random.nextInt(3) > 0) {
            emptyList()
        } else {
            listOf(
                dividend.copy(
                    id = "${dividend.id}-back",
                    quantity = dividend.quantity.negate(),
                    tradeAmount = dividend.tradeAmount.negate(),
                    tradeDate = day
                )
            )
        }

    /** Or a dividend when there is nothing to sell. */
    private fun sellAll(
        asset: Asset,
        held: Int,
        amount: String,
        day: LocalDate
    ) = if (held == 0) {
        trn(TrnType.DIVI, asset, "1", amount, day)
    } else {
        trn(TrnType.SELL, asset, held.toString(), amount, day)
    }

    private fun alone(trns: List<Trn>): Map<LocalDate, List<BigDecimal?>> =
        service(trns).calculate(portfolio, 12).data.series.associate {
            it.date to
                listOf(
                    it.growthOf1000,
                    it.netContributions,
                    it.marketValue,
                    it.cumulativeDividends,
                    it.cumulativeIncome
                )
        }

    private fun together(trns: List<Trn>): Map<LocalDate, List<BigDecimal?>> =
        service(trns).aggregate(listOf(portfolio, second), 12, USD).data.series.associate {
            it.date to
                listOf(
                    it.growthOf1000,
                    it.lifetimeContributions,
                    it.marketValue,
                    it.cumulativeDividends,
                    it.cumulativeIncome
                )
        }

    /** On the days that both charts have; the one cut off after [cut] has no days for what came later. */
    private fun assertSameUpTo(
        cut: LocalDate,
        soFar: Map<LocalDate, List<BigDecimal?>>,
        whole: Map<LocalDate, List<BigDecimal?>>,
        what: String
    ) {
        val days = soFar.keys.filter { it <= cut && it in whole }
        // A portfolio without an entry yet has no chart.
        assertThat(days.isEmpty()).describedAs("$what, up to $cut").isEqualTo(soFar.isEmpty())
        val figures = { chart: Map<LocalDate, List<BigDecimal?>>, day: LocalDate ->
            chart.getValue(day).map { it?.stripTrailingZeros()?.toPlainString() }
        }
        val told = days.associateWith { figures(whole, it) to figures(soFar, it) }
        assertThat(told.filterValues { (later, then) -> later != then }).describedAs("$what, up to $cut").isEmpty()
    }

    private fun service(trns: List<Trn>) = chartService(trns, closes) { pair, _ -> "1".takeUnless { "NZD" in pair } }

    private fun portfolio(id: String) =
        Portfolio(id = id, code = id.uppercase(), currency = USD, base = Currency("USD"), owner = owner)

    private fun share(code: String) = Asset(code = code, id = code, name = code, market = Market("US"))

    private fun trn(
        type: TrnType,
        asset: Asset,
        units: String,
        amount: String,
        date: LocalDate = opened
    ) = Trn(
        trnType = type,
        asset = asset,
        tradeDate = date,
        quantity = BigDecimal(units),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        tradePortfolioRate = BigDecimal.ONE,
        tradeBaseRate = BigDecimal.ONE,
        portfolio = portfolio
    )
}