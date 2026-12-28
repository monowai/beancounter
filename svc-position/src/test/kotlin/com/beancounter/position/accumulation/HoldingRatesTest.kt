package com.beancounter.position.accumulation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

class HoldingRatesTest {
    private val paid = LocalDate.of(2025, 3, 14)
    private val fxService = mock<FxService>()
    private val holdingRates = HoldingRates(fxService, mock<TokenService> { on { bearerToken } doReturn "token" })

    private fun cost(portfolio: Portfolio) =
        Trn(
            trnType = TrnType.EXPENSE,
            asset = Asset("FLAT", market = Market("PRIVATE", currencyId = "USD"), category = "RE"),
            tradeDate = paid,
            tradeAmount = BigDecimal("3000"),
            tradeCurrency = NZD,
            tradeBaseRate = BigDecimal("0.6"),
            portfolio = portfolio
        )

    @Test
    fun `should read the rate of the trade date into the holding's currency`() {
        val rate = FxResponse(FxPairResults(mapOf(NZD_USD to FxRate(NZD, USD, BigDecimal("0.57"), paid))))
        whenever(fxService.getRates(argThat { asksFor(this) }, any())).thenReturn(rate)
        val trn = cost(Portfolio("P", currency = NZD, base = NZD))

        holdingRates.stamp(listOf(trn))

        assertThat(trn.tradeHoldingRate).isEqualByComparingTo("0.57")
    }

    @Test
    fun `should ask for no rate that the transaction holds`() {
        holdingRates.stamp(listOf(cost(Portfolio("P", currency = NZD, base = USD))))

        verify(fxService, never()).getRates(any(), any())
    }

    @Test
    fun `should leave a transaction without a rate when there is none`() {
        whenever(fxService.getRates(any(), any())).doThrow(BusinessException("No rate"))
        val trn = cost(Portfolio("P", currency = NZD, base = NZD))

        holdingRates.stamp(listOf(trn))

        assertThat(trn.tradeHoldingRate).isNull()
    }

    private fun asksFor(request: FxRequest) = request.rateDate == paid.toString() && request.pairs == setOf(NZD_USD)

    private companion object {
        val NZD_USD = IsoCurrencyPair("NZD", "USD")
    }
}
