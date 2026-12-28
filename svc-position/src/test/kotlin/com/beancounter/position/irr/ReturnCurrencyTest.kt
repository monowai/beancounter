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
            Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour(), SellBehaviour())))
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
    ) = getOrThrow(asset).getMoneyValues(bucket).irr.toDouble()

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
        assertThat(positions.totals.getValue(Position.In.BASE).irr.toDouble())
            .isCloseTo(sqrt(1.1) - 1, within(0.0005))
    }
}
