package com.beancounter.position.irr

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.ClassificationClient
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.ReduceBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.marketvalue.FxUtils
import com.beancounter.position.marketvalue.Gains
import com.beancounter.position.marketvalue.MarketValue
import com.beancounter.position.marketvalue.PositionCalculationSupport
import com.beancounter.position.marketvalue.PositionValuationService
import com.beancounter.position.marketvalue.ValuationDataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.math.sqrt

/**
 * A money-weighted return is worked out in one currency: what was paid, at the rate of the day
 * it was paid, against what the holding is worth at the valuation rate.
 */
class ReturnCurrencyTest {
    private val today = LocalDate.of(2026, 1, 2)
    private val twoYearsAgo = today.minusYears(2)
    private val usAsset = Asset("US-1", id = "US-1", market = Market("US", currencyId = "USD"))

    private fun buy(
        portfolio: Portfolio,
        asset: Asset,
        currency: Currency,
        amount: String,
        rate: String = "1"
    ) = Trn(
        trnType = TrnType.BUY,
        asset = asset,
        quantity = BigDecimal("1000"),
        tradeDate = twoYearsAgo,
        tradeAmount = BigDecimal(amount),
        tradeCurrency = currency,
        tradeBaseRate = BigDecimal(rate),
        tradePortfolioRate = BigDecimal(rate),
        portfolio = portfolio
    )

    private fun valued(
        portfolio: Portfolio,
        trns: List<Trn>,
        closes: Map<Asset, String>,
        rates: Map<Pair<Currency, Currency>, String> = emptyMap()
    ): Positions {
        val positions = Positions(portfolio, asAt = today.toString())
        val accumulator =
            Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour(), SellBehaviour(), ReduceBehaviour())))
        trns.forEach { accumulator.accumulate(it, positions) }
        return valuation(closes, rates).value(positions, listOf(mock()))
    }

    private fun valuation(
        closes: Map<Asset, String>,
        rates: Map<Pair<Currency, Currency>, String>
    ): PositionValuationService {
        val prices =
            PriceResponse(
                closes.map { (asset, close) -> MarketData(asset, priceDate = today, close = BigDecimal(close)) }
            )
        val fx =
            FxResponse(
                FxPairResults(
                    rates
                        .map { (pair, rate) ->
                            IsoCurrencyPair(pair.first.code, pair.second.code) to
                                FxRate(pair.first, pair.second, BigDecimal(rate), today)
                        }.toMap()
                )
            )
        val dataSource =
            ValuationDataSource(
                mock<PriceService> { on { getPrices(any(), any()) } doReturn prices },
                mock<FxService> { on { getRates(any(), any()) } doReturn fx },
                FxUtils(),
                mock<ClassificationClient> { on { getClassifications(any()) } doReturn BulkClassificationResponse() },
                mock<TokenService> { on { bearerToken } doReturn "token" }
            )
        val gains = Gains()
        return PositionValuationService(
            marketValue = MarketValue(gains),
            gains = gains,
            dateUtils = DateUtils(),
            positionIrr = PositionIrr(IrrCalculator(minHoldingDays = 365, dateUtils = DateUtils())),
            valuationDataSource = dataSource,
            calculationSupport = PositionCalculationSupport()
        )
    }

    private fun Positions.irr(
        asset: Asset,
        bucket: Position.In
    ) = getOrThrow(asset).getMoneyValues(bucket).irr?.toDouble()

    @Test
    fun `should not mix the settlement currency into the return of a trade`() {
        val portfolio = Portfolio("P", currency = USD, base = USD)
        val trn =
            buy(portfolio, usAsset, USD, "10000").copy(
                cashCurrency = SGD,
                tradeCashRate = BigDecimal("1.34"),
                cashAmount = BigDecimal("-13400")
            )

        val positions = valued(portfolio, listOf(trn), mapOf(usAsset to "11"))

        // 10,000 grew to 11,000 in two years.
        assertThat(positions.irr(usAsset, Position.In.TRADE)).isCloseTo(sqrt(1.1) - 1, within(0.0005))
        assertThat(positions.totals.getValue(Position.In.BASE).irr?.toDouble())
            .isCloseTo(sqrt(1.1) - 1, within(0.0005))
    }

    private val nzAsset = Asset("NZ-1", id = "NZ-1", market = Market("NZX", currencyId = "NZD", currency = NZD))
    private val usdToNzd = "1.666667"

    /** 50,000 USD that grew to 75,000 beside 50,000 NZD that fell to 45,000, the rate never moving. */
    private fun mixed(portfolio: Portfolio): Positions {
        val inNzd = portfolio.base.code == "NZD"
        val toBase = if (inNzd) usdToNzd to "1" else "1" to "0.60"
        return valued(
            portfolio,
            listOf(
                buy(portfolio, usAsset, USD, "50000", toBase.first),
                buy(portfolio, nzAsset, NZD, "50000", toBase.second)
            ),
            mapOf(usAsset to "75", nzAsset to "45"),
            mapOf((USD to NZD) to usdToNzd, (NZD to USD) to "0.60")
        )
    }

    // (75,000 + 45,000 x 0.6) / (50,000 + 50,000 x 0.6) over two years.
    private val mixedReturn = sqrt(102000.0 / 80000.0) - 1

    @Test
    fun `should pool a portfolio's returns in one currency`() {
        listOf(USD, NZD).forEach { base ->
            val totals = mixed(Portfolio("P", currency = base, base = base)).totals

            assertThat(totals.values.map { it.irr?.toDouble() })
                .describedAs(base.code)
                .hasSize(3)
                .allSatisfy { assertThat(it).isCloseTo(mixedReturn, within(0.0005)) }
        }
    }

    @Test
    fun `should pool the return of each group a view can show`() {
        val positions = mixed(Portfolio("P", currency = USD, base = USD))
        val returns = positions.groupReturns

        fun irr(
            groupBy: GroupByPreference,
            key: String,
            bucket: Position.In = Position.In.BASE
        ) = returns.getValue(groupBy).getValue(key).getValue(bucket)?.toDouble()

        assertThat(returns.keys).containsExactlyInAnyOrder(*GroupByPreference.entries.toTypedArray())
        // One group of everything has the portfolio's own return, not the average of its holdings'.
        assertThat(irr(GroupByPreference.ASSET_CLASS, "Equity")).isCloseTo(mixedReturn, within(0.0005))
        assertThat(irr(GroupByPreference.SECTOR, "Unclassified")).isCloseTo(mixedReturn, within(0.0005))
        assertThat(irr(GroupByPreference.MARKET, "US")).isCloseTo(sqrt(1.5) - 1, within(0.0005))
        assertThat(irr(GroupByPreference.MARKET, "NZX")).isCloseTo(sqrt(0.9) - 1, within(0.0005))
        assertThat(irr(GroupByPreference.MARKET_CURRENCY, "NZD", Position.In.TRADE))
            .isCloseTo(sqrt(0.9) - 1, within(0.0005))
        // Dollars of two kinds cannot be added up.
        assertThat(irr(GroupByPreference.ASSET_CLASS, "Equity", Position.In.TRADE)).isNull()
    }

    @Test
    fun `should report each view's return in that view's currency when the rate moves`() {
        // USD 10,000 that is still 10,000 USD: bought at 1.50 NZD, worth 1.80 NZD now.
        val portfolio = Portfolio("P", currency = NZD, base = USD)
        val trn = buy(portfolio, usAsset, USD, "10000").copy(tradePortfolioRate = BigDecimal("1.50"))

        val positions =
            valued(portfolio, listOf(trn), mapOf(usAsset to "10"), mapOf((USD to NZD) to "1.80"))

        val inNzd = sqrt(1.2) - 1
        assertThat(positions.irr(usAsset, Position.In.TRADE)).isCloseTo(0.0, within(0.0005))
        assertThat(positions.irr(usAsset, Position.In.BASE)).isCloseTo(0.0, within(0.0005))
        assertThat(positions.irr(usAsset, Position.In.PORTFOLIO)).isCloseTo(inNzd, within(0.0005))
        val portfolioView = positions.getOrThrow(usAsset).getMoneyValues(Position.In.PORTFOLIO)
        assertThat(portfolioView.lifetimeIrr?.toDouble()).isCloseTo(inNzd, within(0.0005))
        assertThat(portfolioView.roi).isEqualByComparingTo("0.2")
        assertThat(positions.totals.getValue(Position.In.PORTFOLIO).irr?.toDouble()).isCloseTo(inNzd, within(0.0005))
        assertThat(positions.totals.getValue(Position.In.TRADE).irr?.toDouble()).isCloseTo(0.0, within(0.0005))
    }

    @Test
    fun `should total a mixed-currency trade view in base currency`() {
        val totals = mixed(Portfolio("P", currency = USD, base = USD)).totals

        val trade = totals.getValue(Position.In.TRADE)
        assertThat(trade.currency).isEqualTo(USD)
        assertThat(trade.marketValue).isEqualByComparingTo("102000")
        assertThat(trade.purchases).isEqualByComparingTo("80000")
        assertThat(trade.gain).isEqualByComparingTo("22000")
    }

    private fun disposed(type: TrnType): Positions {
        val portfolio = Portfolio("P", currency = USD, base = USD)
        val bought = buy(portfolio, usAsset, USD, "10000")
        val out =
            bought.copy(
                trnType = type,
                tradeDate = bought.tradeDate.plusYears(1),
                tradeAmount = BigDecimal.ZERO,
                price = BigDecimal.ZERO
            )
        return valued(portfolio, listOf(bought, out), mapOf(usAsset to "0"))
    }

    @Test
    fun `should return minus one hundred percent on shares sold for nothing`() {
        val positions = disposed(TrnType.SELL)

        val holding = positions.getOrThrow(usAsset).getMoneyValues(Position.In.TRADE)
        assertThat(holding.totalGain).isEqualByComparingTo("-10000")
        assertThat(holding.roi).isEqualByComparingTo("-1")
        assertThat(holding.irr).isEqualByComparingTo("-1")
        assertThat(positions.totals.getValue(Position.In.BASE).irr).isEqualByComparingTo("-1")
    }

    @Test
    fun `should return nothing on shares transferred out with no stated value`() {
        val positions = disposed(TrnType.REDUCE)

        val holding = positions.getOrThrow(usAsset).getMoneyValues(Position.In.TRADE)
        assertThat(holding.totalGain).isEqualByComparingTo("0")
        assertThat(holding.irr?.toDouble()).isCloseTo(0.0, within(0.0005))
    }

    @Test
    fun `should not round a small holding away before working out its return`() {
        // 40 shares for 4.51 JPY, worth 6.25: a few US cents, but still a gain of 38.6%.
        val portfolio = Portfolio("P", currency = USD, base = USD)
        val jpy = Currency("JPY")
        val jpAsset = Asset("JP-1", id = "JP-1", market = Market("TYO", currencyId = "JPY", currency = jpy))
        val trn = buy(portfolio, jpAsset, jpy, "4.51", "0.006667").copy(quantity = BigDecimal("40"))

        val positions =
            valued(portfolio, listOf(trn), mapOf(jpAsset to "0.15625"), mapOf((jpy to USD) to "0.006667"))

        val inUsd = positions.getOrThrow(jpAsset).getMoneyValues(Position.In.BASE)
        assertThat(inUsd.roi).isEqualByComparingTo("0.385809")
        assertThat(inUsd.irr?.toDouble()).isCloseTo(sqrt(6.25 / 4.51) - 1, within(0.0005))
    }

    @Test
    fun `should count every time a holding was held in the portfolio's return`() {
        // 10,000 doubled and sold after a year, then bought again for 10,000 and still worth that.
        val portfolio = Portfolio("P", currency = USD, base = USD)
        val bought = buy(portfolio, usAsset, USD, "10000")
        val sold = bought.copy(trnType = TrnType.SELL, tradeDate = today.minusYears(1), tradeAmount = BigDecimal("20000"))
        val boughtBack = bought.copy(tradeDate = today.minusYears(1).plusDays(10))

        val positions = valued(portfolio, listOf(bought, sold, boughtBack), mapOf(usAsset to "10"))

        val holding = positions.getOrThrow(usAsset).getMoneyValues(Position.In.BASE)
        assertThat(holding.irr?.toDouble()).isCloseTo(0.0, within(1e-9))
        assertThat(holding.lifetimeIrr?.toDouble()).isGreaterThan(0.5)
        assertThat(positions.totals.getValue(Position.In.BASE).irr).isEqualByComparingTo(holding.lifetimeIrr)
    }
}
