package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.irr.fullAccumulator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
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
            market = Market(TwrBoundary.PRIVATE_MARKET),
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
            assertThat(alone(it).data.series).isNotEmpty.allSatisfy { point ->
                assertThat(listOf(point.growthOf1000, point.netContributions)).containsOnlyNulls()
            }
            assertThat(alone(it).data.leftOut).containsExactly(LeftOut.of(house, LeftOut.Reason.NOT_MEASURED))
            assertThat(together(it).data.series).isNotEmpty.allSatisfy { point ->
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

    private fun alone(vararg trns: Trn) = service(trns.toList()).calculate(portfolio, 12)

    /** In EUR, the base of the portfolio, unless another [view]. */
    private fun together(
        vararg trns: Trn,
        view: Currency = eur
    ) = service(trns.toList()).aggregate(listOf(portfolio), 12, view)

    private fun AggregatedPerformanceResponse.last() = data.series.last()

    private fun service(trns: List<Trn>) =
        performanceService(
            trnService =
                mock<TrnService> {
                    on { query(any<Portfolio>(), any()) } doAnswer { asked ->
                        TrnResponse(trns.filter { it.portfolio.id == asked.getArgument<Portfolio>(0).id })
                    }
                },
            accumulator = fullAccumulator(),
            priceService =
                mock<PriceService> {
                    on { getBulkPrices(any(), any()) } doAnswer { asked ->
                        BulkPriceResponse(
                            closes =
                                asked.getArgument<BulkPriceRequest>(0).dates.associateWith { day ->
                                    listOf(share, other)
                                        .mapNotNull { asset ->
                                            closes(asset, LocalDate.parse(day))?.let { asset.id to BigDecimal(it) }
                                        }.toMap()
                                }
                        )
                    }
                },
            fxRateService =
                mock<FxService> {
                    on { getRates(any(), any()) } doReturn FxResponse(FxPairResults())
                    on { getBulkRates(any(), any()) } doAnswer { asked ->
                        val request = asked.getArgument<BulkFxRequest>(0)
                        BulkFxResponse(request.dates.associateWith { ratesOn(LocalDate.parse(it), request.pairs) })
                    }
                },
            tokenService = mock<TokenService> { on { bearerToken } doReturn "token" },
            cacheService = MemoryCache()
        )

    private fun ratesOn(
        day: LocalDate,
        pairs: Set<IsoCurrencyPair>
    ) = FxPairResults(
        pairs
            .mapNotNull { pair ->
                rates("${pair.from}>${pair.to}", day)?.let {
                    pair to FxRate(Currency(pair.from), Currency(pair.to), BigDecimal(it), day)
                }
            }.toMap()
    )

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