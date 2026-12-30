package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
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
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What charts take money, units and the start of growth from when a rate or a price is not known, or when the
 * deal states another rate than the day had. Unless told otherwise a portfolio is kept in NZD.
 */
class MoneyOfItsDayTest {
    private val eur = Currency("EUR")
    private val today = DateUtils().date
    private val opened = today.minusMonths(6).withDayOfMonth(10)
    private val later = opened.plusMonths(2)
    private val portfolio = Portfolio(id = "day-pf", code = "DAY", currency = NZD, base = eur, owner = owner)
    private val share = Asset(code = "SHARE", id = "SHARE", name = "Share", market = Market("US"))
    private val other = Asset(code = "OTHER", id = "OTHER", name = "Other", market = Market("US"))
    private val house =
        Asset(
            code = "HOUSE",
            id = "HOUSE",
            name = "House",
            market = Market(AssetTraits.PRIVATE_MARKET),
            category = "RE"
        )
    private val dollars =
        Asset(code = "USD", id = "USD", market = Market("CASH"), category = AssetCategory.CASH)
    private val kiwis =
        Asset(code = "NZD", id = "NZD", market = Market("CASH", currencyId = NZD.code), category = AssetCategory.CASH)

    private var closes: (Asset, LocalDate) -> String? = { _, _ -> "10" }
    private var rates: (String, LocalDate) -> String? = { pair, _ ->
        mapOf("USD>NZD" to "1.50", "USD>EUR" to "0.90", "NZD>EUR" to "0.60")[pair]
    }

    @Test
    fun `should not know the growth of what is all outside the chart, nor what was paid for it`() {
        listOf(trn(TrnType.BALANCE, house, "50000", "50000"), trn(TrnType.ADD, house, "30000", "30000")).forEach {
            assertThat(alone(it).data.series.filter { day -> day.date >= opened }).isNotEmpty.allSatisfy { point ->
                assertThat(listOf(point.growthOf1000, point.netContributions)).containsOnlyNulls()
            }
            assertThat(alone(it).data.leftOut).containsExactly(LeftOut.of(house, LeftOut.Reason.NOT_MEASURED))
            assertThat(together(it).data.series.filter { day -> day.date >= opened }).isNotEmpty.allSatisfy { point ->
                assertThat(listOf(point.growthOf1000, point.lifetimeContributions)).containsOnlyNulls()
            }
            assertThat(together(it).data.leftOut).containsExactly(LeftOut.of(house, LeftOut.Reason.NOT_MEASURED))
        }
    }

    @Test
    fun `should not name what is outside the chart beside something in it`() {
        val chart = together(trn(TrnType.BALANCE, house, "50000", "50000"), trn(TrnType.BUY, share, "10", "100"))

        assertThat(chart.data.leftOut).isEmpty()
        assertThat(chart.last().growthOf1000).isEqualByComparingTo("1000")
    }

    @Test
    fun `should name what is outside the chart when it was all there was on a day of it`() {
        val property = trn(TrnType.BALANCE, house, "50000", "50000")
        val bought = trn(TrnType.BUY, share, "10", "100", later)

        listOf(alone(property, bought).data.leftOut, together(property, bought).data.leftOut).forEach {
            assertThat(it).containsExactly(LeftOut.of(house, LeftOut.Reason.NOT_MEASURED))
        }
        assertThat(alone(property, bought.copy(tradeDate = opened)).data.leftOut).isEmpty()
    }

    @Test
    fun `should take what paid for a holding outside growth at the rate of its day, not the deal's`() {
        val held = trn(TrnType.ADD, share, "30", "0")
        val bought =
            trn(TrnType.BUY, share, "2", "1000", later).copy(
                cashAsset = kiwis,
                cashCurrency = NZD,
                cashAmount = BigDecimal("-1520"),
                tradeCashRate = BigDecimal("1.52"),
                tradePortfolioRate = BigDecimal("1.52"),
                tradeBaseRate = BigDecimal("0.95")
            )

        // The 1,520 is NZD, so EUR 912 at 0.60 and not 950.
        assertThat(together(held, bought).last().lifetimeContributions).isEqualByComparingTo("-912")
        assertThat(
            alone(held, bought)
                .data.series
                .last()
                .netContributions
        ).isEqualByComparingTo("-1520")
    }

    @Test
    fun `should take money in another currency at the rate of its day, and at the deal's when it has none`() {
        val paid = trn(TrnType.DEPOSIT, dollars, "100", "100").copy(tradePortfolioRate = BigDecimal("1.45"))
        val bought = trn(TrnType.BUY, share, "10", "100").copy(tradePortfolioRate = BigDecimal("1.45"))
        val paidIn = { trn: Trn ->
            alone(trn)
                .data.series
                .last()
                .netContributions
        }

        listOf(paid, bought).forEach { assertThat(paidIn(it)).isEqualByComparingTo("150") }
        rates = { _, day -> if (day == opened) null else "1.50" }
        listOf(paid, bought).forEach { assertThat(paidIn(it)).isEqualByComparingTo("145") }
        assertThat(paidIn(bought.copy(tradePortfolioRate = BigDecimal.ZERO))).isNull()
    }

    @Test
    fun `should take money from before the chart at the rate of its day too`() {
        val before = today.minusMonths(14)
        rates = { _, day -> if (day == before) "1.40" else "1.50" }
        val paid = trn(TrnType.DEPOSIT, dollars, "100", "100", before).copy(tradePortfolioRate = BigDecimal("1.45"))

        assertThat(
            alone(paid)
                .data.series
                .last()
                .netContributions
        ).isEqualByComparingTo("140")
    }

    @Test
    fun `should take what a sale paid out in another currency`() {
        val bought = trn(TrnType.BUY, share, "10", "100")
        val sold =
            trn(TrnType.SELL, share, "10", "100", later)
                .copy(cashCurrency = eur, cashAmount = BigDecimal("88"), tradeCashRate = BigDecimal("0.88"))
        val paidIn = {
            alone(bought, sold)
                .data.series
                .last()
                .netContributions
        }

        rates = { pair, _ -> if (pair == "EUR>NZD") "1.70" else "1.50" }
        assertThat(paidIn()).isEqualByComparingTo("0.40") // 150 - 88 x 1.70
        rates = { pair, _ -> if (pair == "EUR>NZD") null else "1.50" }
        assertThat(paidIn()).isEqualByComparingTo("0") // The deal says that they were 100 USD.
        val unstated = sold.copy(tradeCashRate = BigDecimal.ZERO)
        assertThat(
            alone(bought, unstated)
                .data.series
                .last()
                .netContributions
        ).isNull()
    }

    @Test
    fun `should start growth at the first close that is known, whatever came before it`() {
        val known = opened.plusDays(3)
        val hasPrice = { day: LocalDate -> day >= known }

        listOf(TrnType.ADD to hasPrice, TrnType.BUY to { _ -> true }).forEach { (type, isPriced) ->
            closes = { _, day -> if (isPriced(day)) "10".takeIf { day < later } ?: "11" else null }
            rates = { _, day -> if (day < known) null else "1.50" }
            val moved = trn(type, share, "10", "95")

            listOf(
                alone(moved).data.series.associate { it.date to it.growthOf1000 },
                together(moved, view = NZD).data.series.associate { it.date to it.growthOf1000 }
            ).forEach { growth ->
                assertThat(growth[opened]).isNull()
                assertThat(growth[known]).isEqualByComparingTo("1000")
                assertThat(growth[today]).isEqualByComparingTo("1100")
            }
        }
    }

    @Test
    fun `should take units moved in at the rate the deal states when the day has none`() {
        rates = { _, day -> if (day < opened.plusDays(3)) null else "1.50" }
        val added = trn(TrnType.ADD, share, "10", "95").copy(tradePortfolioRate = BigDecimal("1.40"))

        assertThat(
            alone(added)
                .data.series
                .last()
                .netContributions
        ).isEqualByComparingTo("140")
    }

    @Test
    fun `should not know what was earned when all that is held is left out`() {
        val chart = alone(trn(TrnType.ADD, share, "70", "0")).data.series.last()

        assertThat(listOf(chart.cumulativeIncome, chart.cumulativeDividends)).containsOnlyNulls()
    }

    @Test
    fun `should know that cash earned nothing beside a holding that is left out`() {
        rates = { _, day -> if (day == later) null else "1.50" }
        val cash = trn(TrnType.DEPOSIT, kiwis, "4000", "4000").copy(tradeCurrency = NZD)
        val noCost = trn(TrnType.ADD, share, "70", "0")
        val bought = trn(TrnType.BUY, share, "10", "100")
        val unrated = trn(TrnType.DIVI, share, "0", "7", later).copy(tradePortfolioRate = BigDecimal.ZERO)

        listOf(arrayOf(cash, noCost), arrayOf(cash, bought, unrated)).forEach { trns ->
            val service = service(trns.toList())
            // The second time from what was kept of the first.
            repeat(2) {
                val alone = service.calculate(portfolio, 12).data
                val together = service.aggregate(listOf(portfolio), 12, NZD).data
                assertThat((alone.leftOut + alone.incomeLeftOut).map { it.code }).containsExactly("SHARE")
                (
                    alone.series.map { it.cumulativeIncome to it.cumulativeDividends } +
                        together.series.map { it.cumulativeIncome to it.cumulativeDividends }
                ).forEach { (income, dividends) ->
                    assertThat(income).isEqualByComparingTo("0")
                    assertThat(dividends).isEqualByComparingTo("0")
                }
            }
        }
    }

    @Test
    fun `should need no rate for money that only moves between two portfolios of a combined chart`() {
        rates = { _, day -> if (day == later) null else "0.60" }
        val payer = portfolio.copy(id = "payer", code = "PAYER")
        val leg = { type: TrnType ->
            trn(type, kiwis, "400", "400", later).copy(
                tradeCurrency = NZD,
                tradePortfolioRate = BigDecimal.ZERO,
                tradeBaseRate = BigDecimal.ZERO,
                callerRef = CallerRef(CallerRef.AUTO_SETTLE, "trade-1", "leg-$type")
            )
        }
        val opening = trn(TrnType.DEPOSIT, kiwis, "500", "500").copy(tradeCurrency = NZD)
        val service =
            service(
                listOf(opening, leg(TrnType.DEPOSIT)) +
                    listOf(opening, leg(TrnType.WITHDRAWAL)).map { it.copy(portfolio = payer) }
            )

        repeat(2) {
            val both = service.aggregate(listOf(portfolio, payer), 12, eur).last()
            assertThat(both.lifetimeContributions).isEqualByComparingTo("600")
            assertThat(both.growthOf1000).isEqualByComparingTo("1000")

            // On its own each paid or was paid an amount that is not known.
            listOf(portfolio, payer).forEach {
                val one = service.aggregate(listOf(it), 12, eur).last()
                assertThat(listOf(one.lifetimeContributions, one.growthOf1000)).containsOnlyNulls()
            }
        }
    }

    @Test
    fun `should not start the growth of portfolios together until money comes in from outside them all`() {
        val payer = portfolio.copy(id = "payer", code = "PAYER")
        closes = { _, day ->
            when {
                day < later -> "99"
                day < later.plusMonths(2) -> "101"
                else -> "110"
            }
        }
        rates = { pair, _ -> if (pair.startsWith("USD")) "1" else "0.60" }
        val leg = { type: TrnType ->
            inNzd(type, "10010").copy(callerRef = CallerRef(CallerRef.AUTO_SETTLE, "trade-1", "leg-$type"))
        }
        val bought =
            listOf(
                trn(TrnType.BUY, share, "100", "10000").paidFrom(kiwis, "10010"),
                leg(TrnType.DEPOSIT),
                leg(TrnType.WITHDRAWAL).copy(portfolio = payer)
            )
        val growth = { trns: List<Trn> ->
            val service = service(trns)
            // The second time from what was kept of the first.
            List(2) {
                service
                    .aggregate(listOf(portfolio, payer), 12, NZD)
                    .data.series
                    .filter { it.date >= opened }
                    .associate { it.date to it.growthOf1000 }
            }
        }
        val paidIn = { day: LocalDate -> inNzd(TrnType.DEPOSIT, "10010", day).copy(portfolio = payer) }

        growth(bought).forEach { assertThat(it.values).isNotEmpty.containsOnlyNulls() }
        growth(bought + paidIn(later)).forEach { days ->
            assertThat(days.filterKeys { it < later }.values).isNotEmpty.containsOnlyNulls()
            assertThat(days[later]).isEqualByComparingTo("1000")
            assertThat(days[today]).isEqualByComparingTo("1089.1089")
        }
        // All of it goes on to the other on the day it comes in, or on a later one.
        listOf(opened, opened.minusDays(5)).forEach { day ->
            growth(bought + paidIn(day)).forEach { days ->
                val steps =
                    days.values
                        .filterNotNull()
                        .distinctBy { it.toDouble() }
                        .takeLast(3)
                assertThat(steps).hasSize(3)
                assertThat(steps[2].toDouble() / steps[0].toDouble()).isCloseTo(110.0 / 99, within(0.0001))
            }
        }
    }

    @Test
    fun `should not start the growth of portfolios together that only got money from each other`() {
        val payer = portfolio.copy(id = "payer", code = "PAYER")
        rates = { pair, _ -> if (pair.startsWith("USD")) "1" else "0.60" }
        closes = { _, day -> if (day < later) "99" else "110" }
        // Each entry in a portfolio that keeps no cash, settled through the other.
        val settled = { trn: Trn, own: Portfolio, other: Portfolio ->
            val paid = trn.cashAmount.signum() < 0
            val leg = { type: TrnType, of: Portfolio ->
                inNzd(type, trn.cashAmount.abs().toPlainString())
                    .copy(portfolio = of, callerRef = CallerRef(CallerRef.AUTO_SETTLE, trn.id, "${trn.id}-$type"))
            }
            listOf(
                trn.copy(portfolio = own),
                leg(TrnType.DEPOSIT, if (paid) own else other),
                leg(TrnType.WITHDRAWAL, if (paid) other else own)
            )
        }
        val buy = trn(TrnType.BUY, share, "100", "10000").paidFrom(kiwis, "10010")
        val sell = trn(TrnType.SELL, share, "20", "2000").paidFrom(kiwis, "-1990")
        val cases =
            mapOf(
                "each pays for the other" to
                    settled(buy.copy(id = "one"), portfolio, payer) + settled(buy.copy(id = "two"), payer, portfolio),
                "proceeds go to the one that paid" to
                    settled(buy.copy(id = "one"), portfolio, payer) + settled(sell.copy(id = "two"), portfolio, payer)
            )

        cases.forEach { (case, trns) ->
            val growth = { paidIn: List<Trn> ->
                val service = service(trns + paidIn)
                // The second time from what was kept of the first.
                List(2) {
                    service
                        .aggregate(listOf(portfolio, payer), 12, NZD)
                        .data.series
                        .filter { it.date >= opened }
                        .associate { it.date to it.growthOf1000 }
                }
            }

            // Money from outside that was all taken out again before is none of what they live off.
            val gone =
                listOf(
                    inNzd(TrnType.DEPOSIT, "500", opened.minusMonths(3)),
                    inNzd(TrnType.WITHDRAWAL, "500", opened.minusMonths(2))
                ).map { it.copy(portfolio = payer) }
            listOf(emptyList(), gone).forEach { before ->
                growth(before).forEach {
                    assertThat(it.values).describedAs(case).isNotEmpty.containsOnlyNulls()
                }
            }
            growth(listOf(inNzd(TrnType.DEPOSIT, "20020", later).copy(portfolio = payer))).forEach { days ->
                assertThat(days.filterKeys { it < later }.values).describedAs(case).isNotEmpty.containsOnlyNulls()
                assertThat(days[later]).describedAs(case).isEqualByComparingTo("1000")
            }
        }
    }

    @Test
    fun `should go on with the rest from the day a holding is stated at nothing`() {
        val home = house.copy(includeInPerformance = true)
        closes = { asset, day ->
            when {
                asset.id == house.id -> "1"
                day < later -> "100"
                day < later.plusMonths(2) -> "105"
                else -> "110"
            }
        }
        val trns =
            arrayOf(
                trn(TrnType.BUY, share, "100", "10000"),
                trn(TrnType.BALANCE, home, "500000", "500000"),
                trn(TrnType.DIVI, share, "0", "20"),
                trn(TrnType.BALANCE, home, "0", "0", later)
            )

        val alone = alone(*trns).data
        val together = together(*trns, view = NZD).data

        val told =
            listOf(
                alone.series.associate { it.date to listOf(it.growthOf1000, it.netContributions, it.cumulativeIncome) },
                together.series.associate {
                    it.date to listOf(it.growthOf1000, it.lifetimeContributions, it.cumulativeIncome)
                }
            )

        told.forEach { days ->
            val eve = days.filterKeys { it >= opened && it < later }.values
            assertThat(eve.map { it[0]?.toInt() to it[1]?.toInt() }).isNotEmpty.containsOnly(1000 to 764970)
            // The dividend of 30 was paid out.
            val (growth, paidIn, income) = days.getValue(later)
            assertThat(growth).isEqualByComparingTo("1050")
            assertThat(paidIn).isEqualByComparingTo("14970")
            assertThat(income).isEqualByComparingTo("30")
            assertThat(days.getValue(today)[0]).isEqualByComparingTo("1100")
        }
    }

    @Test
    fun `should not go on with a rest that no money ever came in for when a holding drops out`() {
        val pension = house.copy(includeInPerformance = true, category = AssetCategory.POLICY)
        val dealt = later.plusMonths(1)
        closes = { asset, day ->
            when {
                asset.id == pension.id -> "1"
                day < later.minusDays(1) -> "99"
                day < later -> "101"
                day <= dealt -> "102"
                else -> "110"
            }
        }
        val bought = trn(TrnType.BUY, share, "100", "10000").copy(tradeCurrency = NZD).paidFrom(kiwis, "10010")
        val stated = { amount: String, day: LocalDate ->
            trn(TrnType.BALANCE, pension, amount, amount, day).copy(tradeCurrency = NZD)
        }
        rates = { pair, _ -> if (pair.startsWith("USD")) "1" else "0.60" }
        val opening = listOf(bought, stated("500000", opened))
        val paidIn = { day: LocalDate -> inNzd(TrnType.DEPOSIT, "10010", day) }

        val moreAtNoCost = stated("20000", later).copy(trnType = TrnType.ADD, tradeAmount = BigDecimal.ZERO)
        listOf(stated("520000", later), stated("0", later), moreAtNoCost).forEach { restated ->
            chartsOf(opening + restated).forEach { days ->
                assertThat(days.filterKeys { it >= opened && it < later }.values).isNotEmpty.doesNotContainNull()
                assertThat(days.filterKeys { it >= later }.values).isNotEmpty.containsOnlyNulls()
            }
            chartsOf(opening + restated + paidIn(opened)).forEach { days ->
                assertThat(days.getValue(later)?.toDouble()).isCloseTo(1010.30, within(0.01))
                assertThat(days.getValue(today)?.toDouble()).isCloseTo(1089.54, within(0.01))
            }
            // Money that comes later takes it up from the last level, at the close of its day.
            chartsOf(opening + restated + paidIn(dealt)).forEach { days ->
                assertThat(days.filterKeys { it >= later && it < dealt }.values).isNotEmpty.containsOnlyNulls()
                assertThat(days.getValue(dealt)?.toDouble()).isCloseTo(1000.40, within(0.01))
                assertThat(days.getValue(today)?.toDouble()).isCloseTo(1078.86, within(0.01))
            }
        }
        chartsOf(opening).forEach { assertThat(it.getValue(today)?.toDouble()).isCloseTo(1002.20, within(0.01)) }
    }

    @Test
    fun `should start at the first close above nothing once money came in, whatever was owed or held before`() {
        // Owed again while money comes in, and worth more than that from the 20th, which is no date of the chart.
        val above = later.plusMonths(1).withDayOfMonth(20)
        closes = { _, day ->
            when {
                day < later -> "99"
                day < later.plusDays(5) -> "101"
                day < above -> "98"
                day < above.plusDays(5) -> "103"
                else -> "110"
            }
        }
        rates = { pair, _ -> if (pair.startsWith("USD")) "1" else "0.60" }
        val trns =
            listOf(
                trn(TrnType.BUY, share, "100", "10000").copy(tradeCurrency = NZD).paidFrom(kiwis, "10010"),
                trn(TrnType.DIVI, share, "0", "0.01", later),
                inNzd(TrnType.DEPOSIT, "30", later.plusDays(6))
            )

        // Up from 320 to 1,020.
        chartsOf(trns).forEach { assertThat(it.getValue(today)?.toDouble()).isCloseTo(3187.5, within(0.1)) }
    }

    @Test
    fun `should ask once for the prices of a chart whose holdings are not the same throughout`() {
        var timesAsked = 0
        closes = { asset, day ->
            if (asset == share && day == today) timesAsked++
            "10"
        }
        val trns = arrayOf(trn(TrnType.BUY, share, "10", "100"), trn(TrnType.ADD, other, "10", "0", later))

        alone(*trns)
        assertThat(timesAsked).isEqualTo(1)
        together(*trns)
        assertThat(timesAsked).isEqualTo(2)
    }

    @Test
    fun `should grow by nothing when all there is was taken back the same day`() {
        val taken = trn(TrnType.DEDUCTION, kiwis, "435.80", "435.80").copy(tradeCurrency = NZD)
        val back = taken.copy(quantity = BigDecimal("-435.80"), tradeAmount = BigDecimal("-435.80"))

        assertThat(growthFrom(today.minusMonths(12), taken, back)).isNotEmpty.allSatisfy {
            assertThat(it).isEqualByComparingTo("1000")
        }
    }

    @Test
    fun `should earn nothing by an entry reversed the same day, without a rate for it`() {
        rates = { _, day -> if (day == later) null else "1.50" }
        val bought = trn(TrnType.BUY, share, "10", "100")
        listOf(dollars to TrnType.INCOME, share to TrnType.INCOME, share to TrnType.DIVI).forEach { (asset, type) ->
            val entry = trn(type, asset, "29", "29", later).copy(tradePortfolioRate = BigDecimal.ZERO)
            val reversal = entry.copy(tradeAmount = BigDecimal("-29"), quantity = BigDecimal("-29"))

            val chart = together(bought, entry, reversal, view = NZD).data
            assertThat(chart.series.last().cumulativeIncome).isEqualByComparingTo("0")
            assertThat(chart.incomeLeftOut + chart.leftOut).isEmpty()
        }
    }

    @Test
    fun `should show growth again when what was owed until a sale settled is gone`() {
        closes = { _, day -> if (day < later) "10" else "12" }
        val trns =
            arrayOf(
                trn(TrnType.BUY, share, "10", "100"),
                trn(TrnType.SELL, share, "10", "120", later),
                // Bought and sold on one day: what paid for it only comes in three days on.
                trn(TrnType.BUY, other, "5", "50", later.plusMonths(1)).paidFrom(kiwis, "75"),
                trn(TrnType.SELL, other, "5", "50", later.plusMonths(1)),
                trn(TrnType.DEPOSIT, kiwis, "75", "75", later.plusMonths(1).plusDays(3)).copy(tradeCurrency = NZD)
            )

        val growth = alone(*trns).data.series.associate { it.date to it.growthOf1000 }

        assertThat(growth[later]).isEqualByComparingTo("1200")
        assertThat(growth[later.plusMonths(1)]).isNull()
        assertThat(growth[later.plusMonths(1).plusDays(3)]).isEqualByComparingTo("1200")
        assertThat(growth[today]).isEqualByComparingTo("1200")
    }

    @Test
    fun `should not start growth with a balance of nothing`() {
        listOf(house, house.copy(includeInPerformance = true), kiwis).forEach { asset ->
            val empty = trn(TrnType.BALANCE, asset, "0", "0")

            assertThat(growthFrom(today.minusMonths(12), empty)).isNotEmpty.allSatisfy {
                assertThat(it).isEqualByComparingTo("1000")
            }
            assertThat(alone(empty).data.leftOut + together(empty).data.leftOut).isEmpty()
        }
    }

    @Test
    fun `should not know growth from an entry on that is only taken back another day`() {
        val taken = inNzd(TrnType.DEDUCTION, "100")
        val back = inNzd(TrnType.DEDUCTION, "-100", later)

        listOf(growthByDay(taken, back), growthTogetherByDay(taken, back)).forEach { growth ->
            assertThat(growth.filterKeys { it >= opened }.values).isNotEmpty.containsOnlyNulls()
            assertThat(growth.filterKeys { it < opened }.values).isNotEmpty.allSatisfy {
                assertThat(it).isEqualByComparingTo("1000")
            }
        }
    }

    @Test
    fun `should tell the same of a day with only a property outside the chart, whatever is bought later`() {
        val property = trn(TrnType.BALANCE, house, "50000", "50000")
        val bought = trn(TrnType.BUY, share, "10", "90", later)
        val told = { trns: List<Trn> ->
            val of = trns.toTypedArray()
            listOf(
                alone(*of).data.series.associate { it.date to (it.growthOf1000 to it.netContributions) },
                together(*of, view = NZD).data.series.associate { it.date to (it.growthOf1000 to it.netContributions) }
            )
        }

        told(listOf(property)).zip(told(listOf(property, bought))).forEach { (without, with) ->
            val shared = with.keys.filter { it < later && it in without }
            assertThat(shared.filter { it >= opened }).isNotEmpty
            assertThat(shared.map { with[it] }).isEqualTo(shared.map { without[it] })
            shared.filter { it < opened }.forEach { day ->
                assertThat(with.getValue(day).first).isEqualByComparingTo("1000")
                assertThat(with.getValue(day).second).isEqualByComparingTo("0")
            }
            shared.filter { it >= opened }.forEach { assertThat(with[it]).isEqualTo(null to null) }
            val first = with.keys.filter { it >= later }.min()
            assertThat(with.getValue(first).first).isEqualByComparingTo("1000")
            assertThat(with.getValue(first).second).isNotNull()
        }
    }

    @Test
    fun `should know money of the rest alone on a day when all that is held is left out`() {
        val noCost = trn(TrnType.ADD, share, "70", "0")
        val fee = trn(TrnType.EXPENSE, other, "0", "20", later)
        val alone = alone(noCost, fee).data
        val together = together(noCost, fee, view = NZD).data

        listOf(
            alone.series.associate { it.date to (it.growthOf1000 to it.netContributions) },
            together.series.associate { it.date to (it.growthOf1000 to it.lifetimeContributions) }
        ).forEach { days ->
            days.filterKeys { it < opened }.values.forEach { (growth, paidIn) ->
                assertThat(growth).isEqualByComparingTo("1000")
                assertThat(paidIn).isEqualByComparingTo("0")
            }
            days.filterKeys { it >= opened }.values.forEach { (growth, _) -> assertThat(growth).isNull() }
            assertThat(days.filterKeys { it >= opened && it < later }.values.map { it.second })
                .isNotEmpty
                .containsOnlyNulls()
            days.filterKeys { it >= later }.values.forEach { (_, paidIn) ->
                assertThat(paidIn).isEqualByComparingTo("30")
            }
        }
        assertThat(alone.leftOut + together.leftOut).isEqualTo(List(2) { LeftOut.of(share, LeftOut.Reason.NO_COST) })
    }

    @Test
    fun `should not know the growth of what was dealt in but never worth anything`() {
        val fee = trn(TrnType.EXPENSE, share, "0", "50")
        val sameDay = arrayOf(trn(TrnType.BUY, share, "10", "100"), trn(TrnType.SELL, share, "10", "120"))
        val atCost = arrayOf(trn(TrnType.BUY, share, "10", "100"), trn(TrnType.SELL, share, "10", "100"))
        val beforeTheChart = today.minusMonths(14)

        listOf(arrayOf(fee), sameDay, atCost).forEach { trns ->
            assertThat(growthFrom(opened, *trns)).isNotEmpty.containsOnlyNulls()
            assertThat(
                growthFrom(today.minusMonths(12), *trns.map { it.copy(tradeDate = beforeTheChart) }.toTypedArray())
            ).isNotEmpty
                .containsOnlyNulls()
        }
    }

    @Test
    fun `should start growth at the first close that is worth something after such dealing`() {
        val fee = trn(TrnType.EXPENSE, share, "0", "50")
        closes = { _, day -> if (day <= later) "10" else "11" }

        val growth =
            alone(fee, trn(TrnType.BUY, share, "10", "95", later)).data.series.associate {
                it.date to
                    it.growthOf1000
            }

        assertThat(growth[opened]).isNull()
        assertThat(growth[later]).isEqualByComparingTo("1000")
        assertThat(growth[today]).isEqualByComparingTo("1100")
    }

    @Test
    fun `should start growth at the first close above nothing once money came in, though it was spent by then`() {
        val spentAtOnce = arrayOf(inNzd(TrnType.DEPOSIT, "100"), inNzd(TrnType.DEDUCTION, "100"))
        val spentBefore = arrayOf(inNzd(TrnType.WITHDRAWAL, "70"), inNzd(TrnType.DEPOSIT, "30", opened.plusDays(5)))

        listOf(spentAtOnce, spentBefore).forEach { spent ->
            val trns = spent + inNzd(TrnType.INCOME, "50", later) + inNzd(TrnType.INCOME, "5", later.plusDays(9))
            val worth = if (spent === spentAtOnce) "1100" else "1500"

            listOf(growthByDay(*trns), growthTogetherByDay(*trns)).forEach { growth ->
                assertThat(growth[opened]).isNull()
                assertThat(growth[later]).isEqualByComparingTo("1000")
                assertThat(growth[today]).isEqualByComparingTo(worth)
            }
        }
        // Nobody ever paid anything in.
        val unpaid = arrayOf(inNzd(TrnType.WITHDRAWAL, "70"), inNzd(TrnType.INCOME, "80", later))
        assertThat(growthByDay(*unpaid)[today]).isNull()
    }

    @Test
    fun `should go on after an empty spell from the first close after money came back`() {
        val back = later.plusMonths(1)
        val growth =
            growthByDay(
                inNzd(TrnType.DEPOSIT, "100"),
                inNzd(TrnType.INCOME, "20", opened.plusDays(5)),
                inNzd(TrnType.WITHDRAWAL, "120", opened.plusDays(6)),
                inNzd(TrnType.INCOME, "50", later),
                inNzd(TrnType.DEPOSIT, "50", back),
                inNzd(TrnType.INCOME, "10", back.plusDays(5))
            )

        assertThat(growth[opened.plusDays(6)]).isEqualByComparingTo("1200")
        assertThat(growth.filterKeys { it >= later && it < back }.values).containsOnlyNulls()
        assertThat(growth[back]).isEqualByComparingTo("1200")
        assertThat(growth[today]).isEqualByComparingTo("1320")
    }

    private fun inNzd(
        type: TrnType,
        amount: String,
        date: LocalDate = opened
    ) = trn(type, kiwis, amount, amount, date).copy(
        tradeCurrency = NZD,
        tradePortfolioRate = BigDecimal.ONE,
        tradeBaseRate = BigDecimal("0.60"),
        cashAsset = kiwis.takeIf { type == TrnType.INCOME },
        cashAmount = BigDecimal(amount),
        tradeCashRate = BigDecimal.ONE
    )

    private fun growthByDay(vararg trns: Trn) =
        alone(*trns)
            .data.series
            .associate { it.date to it.growthOf1000 }

    private fun growthTogetherByDay(vararg trns: Trn) =
        together(*trns, view = NZD).data.series.associate { it.date to it.growthOf1000 }

    @Test
    fun `should keep the growth level of what was sold before the chart starts`() {
        val before = today.minusMonths(14)
        val sold = trn(TrnType.SELL, share, "10", "120", before.plusDays(9))

        assertThat(growthFrom(opened, trn(TrnType.BUY, share, "10", "100", before), sold)).allSatisfy {
            assertThat(it).isEqualByComparingTo("1000")
        }
    }

    /** From [day] on, of the portfolio alone and in a combined chart. */
    private fun growthFrom(
        day: LocalDate,
        vararg trns: Trn
    ) = alone(*trns)
        .data.series
        .filter { it.date >= day }
        .map { it.growthOf1000 } +
        together(*trns)
            .data.series
            .filter { it.date >= day }
            .map { it.growthOf1000 }

    private fun Trn.paidFrom(
        account: Asset,
        amount: String
    ) = copy(
        cashAsset = account,
        cashCurrency = account.market.currency,
        cashAmount = BigDecimal(amount).negate(),
        tradeCashRate = BigDecimal("1.50")
    )

    /** Growth by day, alone and together. */
    private fun chartsOf(trns: List<Trn>): List<Map<LocalDate, BigDecimal?>> =
        listOf(
            alone(*trns.toTypedArray()).data.series.associate { it.date to it.growthOf1000 },
            together(*trns.toTypedArray(), view = NZD).data.series.associate { it.date to it.growthOf1000 }
        )

    private fun alone(vararg trns: Trn) = service(trns.toList()).calculate(portfolio, 12)

    /** In EUR, the base of the portfolio, unless another [view]. */
    private fun together(
        vararg trns: Trn,
        view: Currency = eur
    ) = service(trns.toList()).aggregate(listOf(portfolio), 12, view)

    private fun AggregatedPerformanceResponse.last() = data.series.last()

    private fun service(trns: List<Trn>) = chartService(trns, closes, rates)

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
        tradeCurrency = asset.market.currency,
        tradePortfolioRate = BigDecimal("1.50"),
        tradeBaseRate = BigDecimal("0.90"),
        portfolio = portfolio
    )
}