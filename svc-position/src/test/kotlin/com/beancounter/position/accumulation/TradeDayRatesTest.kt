package com.beancounter.position.accumulation

import com.beancounter.client.FxService
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

class TradeDayRatesTest {
    private val traded = LocalDate.of(2024, 5, 14)
    private val usdToSgd = IsoCurrencyPair("USD", "SGD")
    private val own = Portfolio("P", currency = NZD, base = USD)
    private val buy =
        Trn(
            trnType = TrnType.BUY,
            asset = Asset("AAA", id = "AAA", market = Market("US", currencyId = "USD")),
            tradeDate = traded,
            quantity = BigDecimal.TEN,
            tradeAmount = BigDecimal("1000"),
            tradePortfolioRate = BigDecimal("1.62"),
            tradeBaseRate = BigDecimal.ONE,
            portfolio = own
        )
    private val fxService =
        mock<FxService> {
            on { getRates(any(), any()) } doReturn FxResponse(FxPairResults(rate("1.35", traded)))
            on { getBulkRates(any(), any()) } doReturn BulkFxResponse()
        }
    private val rates = TradeDayRates(fxService, mock { on { bearerToken } doReturn "token" })

    private fun rate(
        rate: String,
        date: LocalDate
    ) = mapOf(usdToSgd to FxRate(USD, SGD, BigDecimal(rate), date))

    private fun stored(from: LocalDate) =
        whenever(fxService.getBulkRates(any(), any()))
            .thenReturn(BulkFxResponse(mapOf("$traded" to FxPairResults(rate("1.34", from)))))

    private fun inSgd(trn: Trn = buy) = rates.restate(listOf(trn), own.copy(currency = SGD)).single()

    @Test
    fun `should leave trns that are in the view's currencies already as they are`() {
        assertThat(rates.restate(listOf(buy), own).single()).isSameAs(buy)
        verify(fxService, never()).getBulkRates(any(), any())
    }

    @Test
    fun `should use the stored rate of the day, or of the last one the market was open`() {
        stored(from = traded.minusDays(3))

        assertThat(inSgd().tradePortfolioRate).isEqualByComparingTo("1.34")
        verify(fxService, never()).getRates(any(), any())
    }

    @Test
    fun `should ask for the day's rate when the stored one is of long before`() {
        stored(from = traded.minusMonths(2))

        assertThat(inSgd().tradePortfolioRate).isEqualByComparingTo("1.35")
        verify(fxService).getRates(argThat<FxRequest> { rateDate == "$traded" }, any())
    }

    @Test
    fun `should hold no rate when the day has none`() {
        whenever(fxService.getRates(any(), any())).thenReturn(FxResponse(FxPairResults()))

        assertThat(inSgd().tradePortfolioRate).isEqualByComparingTo("0")
    }

    @Test
    fun `should keep the rate the trade was booked at where it has one`() {
        val swapped = rates.restate(listOf(buy), own.copy(currency = USD, base = NZD)).single()

        assertThat(swapped.tradePortfolioRate).isEqualByComparingTo("1")
        assertThat(swapped.tradeBaseRate).isEqualByComparingTo("1.62")
        verify(fxService, never()).getBulkRates(any(), any())
    }

    @Test
    fun `should not make up a rate the trade was booked without`() {
        val swapped = rates.restate(listOf(buy.copy(tradePortfolioRate = BigDecimal.ZERO)), own.copy(base = NZD))

        assertThat(swapped.single().tradeBaseRate).isEqualByComparingTo("0")
    }

    @Test
    fun `should still know the rate into the holding's currency`() {
        val cost = buy.copy(trnType = TrnType.EXPENSE, tradeCurrency = NZD, tradeBaseRate = BigDecimal("0.61"))

        assertThat(inSgd(cost).tradeHoldingRate).isEqualByComparingTo("0.61")
    }

    @Test
    fun `should read the rates of several portfolios at once`() {
        stored(from = traded)
        val other = Portfolio("Q", currency = USD, base = USD)

        val restated =
            rates.restateEach(
                listOf(
                    own.copy(currency = SGD) to listOf(buy),
                    other.copy(currency = SGD) to listOf(buy.copy(portfolio = other))
                )
            )

        assertThat(restated.map { it.first.code }).containsExactly("P", "Q")
        assertThat(restated.map { it.second.single().tradePortfolioRate })
            .allSatisfy { assertThat(it).isEqualByComparingTo("1.34") }
        verify(fxService).getBulkRates(any(), any())
    }
}