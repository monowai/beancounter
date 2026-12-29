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
            assertThat(alone(it).data.leftOut.map(LeftOut::assetId)).containsExactly(house.id)
            assertThat(together(it).data.series).isNotEmpty.allSatisfy { point ->
                assertThat(listOf(point.growthOf1000, point.lifetimeContributions)).containsOnlyNulls()
            }
            assertThat(together(it).data.leftOut.map(LeftOut::assetId)).containsExactly(house.id)
        }
    }

    @Test
    fun `should not name what is outside the chart beside something in it`() {
        val chart = together(trn(TrnType.BALANCE, house, "50000", "50000"), trn(TrnType.BUY, share, "10", "100"))

        assertThat(chart.data.leftOut).isEmpty()
        assertThat(chart.last().growthOf1000).isEqualByComparingTo("1000")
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
            trnService = mock<TrnService> { on { query(any<Portfolio>(), any()) } doReturn TrnResponse(trns) },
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
            tokenService = mock<TokenService> { on { bearerToken } doReturn "token" }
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