package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.PastRates
import com.beancounter.position.accumulation.TradeDayRates
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.math.BigDecimal

class PerformanceInputsTest {
    private val eur = Currency("EUR")
    private val inUsd = Portfolio("P", currency = USD, base = USD)

    @Test
    fun `should ask once for the rates of past days that several charts in another currency need`() {
        val bought =
            Trn(
                trnType = TrnType.BUY,
                asset = Asset(code = "SHARE", id = "SHARE", market = Market("US")),
                quantity = BigDecimal.TEN,
                tradeDate = DateUtils().date.minusMonths(3),
                tradeAmount = BigDecimal("1000"),
                tradeCurrency = USD,
                portfolio = inUsd,
                status = TrnStatus.SETTLED
            )
        val trns = mock<TrnService> { on { query(any<Portfolio>(), any()) } doReturn TrnResponse(listOf(bought)) }
        val token = mock<TokenService> { on { bearerToken } doReturn "token" }
        val rate = FxRate(USD, eur, BigDecimal("0.90"), bought.tradeDate)
        val fx =
            mock<FxService> {
                on { getBulkRates(any(), any()) } doAnswer { asked ->
                    val rates = FxPairResults(mapOf(IsoCurrencyPair(USD.code, eur.code) to rate))
                    BulkFxResponse(asked.getArgument<BulkFxRequest>(0).dates.associateWith { rates })
                }
            }
        val inputs = PerformanceInputs(trns, mock(), TradeDayRates(fx, token, PastRates()), token, TwrBoundary())

        repeat(2) {
            assertThat(inputs.transactions(inUsd.copy(currency = eur)).single().tradePortfolioRate)
                .isEqualByComparingTo("0.90")
        }

        verify(fx, times(1)).getBulkRates(any(), any())
    }
}