package com.beancounter.position.valuation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.HoldingRates
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.TradeDayRates
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.holdings.PositionService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Two NZD portfolios seen together in SGD. What was paid, and what a sale gained, is what it came to in SGD on
 * the day of each trade, however the rate has moved since.
 */
class PortfoliosInOneCurrencyTest {
    private val valued = LocalDate.of(2026, 6, 30)
    private val march = LocalDate.of(2024, 3, 4)
    private val september = LocalDate.of(2025, 9, 1)
    private val asset = Asset("AAA", id = "AAA", market = Market("US", currencyId = USD.code))
    private val savings = Portfolio("SAVINGS", currency = NZD, base = NZD)
    private val trading = Portfolio("TRADING", currency = NZD, base = NZD)
    private val inSgd = Portfolio("ALL", currency = SGD, base = SGD)

    /** What USD 1 buys in SGD. */
    private val rates = mapOf(march to "1.30", september to "1.25", valued to "1.50")
    private val trns =
        mapOf(
            savings.id to listOf(trn(savings, march, "1000")),
            trading.id to
                listOf(trn(trading, march, "2000"), trn(trading, september, "2400", TrnType.SELL))
        )
    private val tokenService = mock<TokenService> { on { bearerToken } doReturn "token" }
    private val fxService =
        mock<FxService> {
            on { getBulkRates(any(), any()) } doAnswer { asked ->
                BulkFxResponse(
                    asked.getArgument<BulkFxRequest>(0).dates.associateWith { usdToSgd(LocalDate.parse(it)) }
                )
            }
        }
    private val portfolioPositions =
        PortfolioPositions(
            mock<TrnService> {
                on { query(any<Portfolio>(), any()) } doAnswer {
                    TrnResponse(trns.getValue(it.getArgument<Portfolio>(0).id))
                }
            },
            PositionService(
                Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour(), SellBehaviour()))),
                HoldingRates(fxService, tokenService)
            ),
            mock(),
            tokenService,
            TradeDayRates(fxService, tokenService)
        )

    private fun usdToSgd(date: LocalDate) =
        FxPairResults(
            mapOf(IsoCurrencyPair("USD", "SGD") to FxRate(USD, SGD, BigDecimal(rates.getValue(date)), date))
        )

    private fun trn(
        portfolio: Portfolio,
        date: LocalDate,
        amount: String,
        trnType: TrnType = TrnType.BUY
    ) = Trn(
        trnType = trnType,
        asset = asset,
        quantity = BigDecimal.TEN,
        tradeDate = date,
        tradeAmount = BigDecimal(amount),
        tradePortfolioRate = BigDecimal("1.60"),
        tradeBaseRate = BigDecimal("1.60"),
        portfolio = portfolio
    )

    private val together =
        portfolioPositions.each(listOf(savings, trading), "$valued", inSgd).associate { (portfolio, positions) ->
            portfolio.id to positions.getOrThrow(asset).getMoneyValues(Position.In.PORTFOLIO)
        }

    @Test
    fun `should cost a purchase at the rate of the day it was made`() {
        assertThat(together.getValue(savings.id).costBasis).isEqualByComparingTo("1300")
    }

    @Test
    fun `should gain on a sale what it fetched on its day, less what was paid on the day of the purchase`() {
        val sold = together.getValue(trading.id)

        assertThat(sold.purchases).isEqualByComparingTo("2600")
        assertThat(sold.sales).isEqualByComparingTo("3000")
        assertThat(sold.realisedGain).isEqualByComparingTo("400")
    }
}