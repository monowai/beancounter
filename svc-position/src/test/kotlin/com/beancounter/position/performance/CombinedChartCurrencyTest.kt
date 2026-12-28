package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.nzdCashBalance
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A portfolio of 1,000 NZD in cash, seen in USD: 600 on the day it was paid in, 700 today. What the
 * currency gained is part of the return in USD, so each day is converted at its own rate.
 */
class CombinedChartCurrencyTest {
    private val today = DateUtils().date
    private val opened = today.minusMonths(12)
    private val portfolio = Portfolio(id = "nz", code = "NZ", currency = NZD, base = NZD, owner = owner)
    private val deposit =
        Trn(
            trnType = TrnType.DEPOSIT,
            asset = nzdCashBalance,
            tradeDate = opened,
            quantity = BigDecimal("1000"),
            tradeAmount = BigDecimal("1000"),
            tradeCurrency = NZD,
            cashCurrency = NZD,
            cashAmount = BigDecimal("1000"),
            tradeCashRate = BigDecimal.ONE,
            portfolio = portfolio
        )

    private fun combined(rateOn: (LocalDate) -> String?) =
        performanceService(
            trnService =
                mock<TrnService> { on { query(any<Portfolio>(), any()) } doReturn TrnResponse(listOf(deposit)) },
            accumulator =
                Accumulator(TrnBehaviourFactory(listOf(DepositBehaviour(CashAccumulator(CurrencyResolver()))))),
            priceService = mock(),
            fxRateService =
                mock<FxService> {
                    on { getRates(any(), any()) } doReturn FxResponse(FxPairResults())
                    on { getBulkRates(any(), any()) } doAnswer { asked ->
                        val dates = asked.getArgument<BulkFxRequest>(0).dates.map(LocalDate::parse)
                        BulkFxResponse(dates.associate { "$it" to FxPairResults(ratesOn(it, rateOn)) })
                    }
                },
            tokenService = mock<TokenService> { on { bearerToken } doReturn "token" }
        ).aggregate(listOf(portfolio), 12, USD).data

    private fun ratesOn(
        date: LocalDate,
        rateOn: (LocalDate) -> String?
    ) = rateOn(date)
        ?.let { mapOf(IsoCurrencyPair("NZD", "USD") to FxRate(NZD, USD, BigDecimal(it), date)) }
        .orEmpty()

    @Test
    fun `should value each day at its own rate`() {
        val chart = combined { if (it == opened) "0.60" else "0.70" }

        val first = chart.series.first()
        val last = chart.series.last()
        assertThat(first.marketValue).isEqualByComparingTo("600")
        assertThat(last.marketValue).isEqualByComparingTo("700")
        assertThat(last.lifetimeContributions).isEqualByComparingTo("600")
        assertThat(last.growthOf1000).isEqualByComparingTo("1166.6667")
        assertThat(chart.xirr).isEqualByComparingTo("0.166667")
    }

    @Test
    fun `should not know the values without a rate`() {
        val chart = combined { null }

        assertThat(chart.series).isNotEmpty.allSatisfy {
            assertThat(listOf(it.marketValue, it.growthOf1000, it.netContributions, it.investmentGain))
                .containsOnlyNulls()
        }
        assertThat(chart.xirr).isNull()
    }

    @Test
    fun `should not know what was paid in on a day without a rate`() {
        val chart = combined { if (it == opened) null else "0.70" }

        assertThat(chart.series.last().marketValue).isEqualByComparingTo("700")
        assertThat(chart.series.last().lifetimeContributions).isNull()
    }
}