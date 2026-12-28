package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.AggregatedPerformanceData
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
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
 * Two portfolios on one chart, each with a purchase on a day the other had none. A share is worth 100 until
 * the second purchase, and 120 from that day on.
 */
class CombinedGrowthTest {
    private val today = DateUtils().date
    private val opened = today.minusMonths(12)
    private val rose = today.minusMonths(6).withDayOfMonth(17)
    private val shares = Asset(code = "SHARES", id = "SHARES-id", market = Market("US"))
    private val first = portfolio("FIRST")
    private val second = portfolio("SECOND")
    private val trns =
        mapOf(
            first.id to listOf(buy(first, opened, units = "10", amount = "1000")),
            second.id to listOf(buy(second, rose, units = "5", amount = "600"))
        )

    private val trnService =
        mock<TrnService> {
            on { query(any<Portfolio>(), any()) } doAnswer {
                TrnResponse(trns.getValue(it.getArgument<Portfolio>(0).id))
            }
        }
    private val priceService =
        mock<PriceService> {
            on { getBulkPrices(any(), any()) } doAnswer { asked ->
                val dates = asked.getArgument<BulkPriceRequest>(0).dates
                BulkPriceResponse(dates.associateWith { listOf(closeOn(LocalDate.parse(it))) })
            }
        }
    private val service =
        performanceService(
            trnService = trnService,
            accumulator = Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour()))),
            priceService = priceService,
            fxRateService = mock<FxService>(),
            tokenService = mock<TokenService> { on { bearerToken } doReturn "token" }
        )

    @Test
    fun `should value every portfolio at the prices of the day only one of them moved on`() {
        val day = combined().series.single { it.date == rose }

        // 10 shares and 5 shares, both at that day's 120.
        assertThat(day.marketValue).isEqualByComparingTo("1800")
        assertThat(day.growthOf1000).isEqualByComparingTo("1200")
        assertThat(day.lifetimeContributions).isEqualByComparingTo("1600")
    }

    @Test
    fun `should value every portfolio on the same days`() {
        val flowDays = combined().series.map { it.date }

        assertThat(flowDays).contains(opened, rose, today).doesNotHaveDuplicates().isSorted()
    }

    private fun combined(): AggregatedPerformanceData = service.aggregate(listOf(first, second), 12, USD).data

    private fun closeOn(date: LocalDate) =
        MarketData(shares, priceDate = date, close = BigDecimal(if (date < rose) "100" else "120"))

    private fun portfolio(code: String) = Portfolio(id = code, code = code, currency = USD, base = USD, owner = owner)

    private fun buy(
        portfolio: Portfolio,
        date: LocalDate,
        units: String,
        amount: String
    ) = Trn(
        trnType = TrnType.BUY,
        asset = shares,
        tradeDate = date,
        quantity = BigDecimal(units),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        portfolio = portfolio
    )
}