package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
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
import com.beancounter.position.Constants.Companion.usdCashBalance
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CostAdjustBehaviour
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import com.beancounter.position.performance.cache.CachedSnapshot
import com.beancounter.position.performance.cache.PerformanceCacheService
import com.beancounter.position.performance.cache.SeriesKey
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What happens between two of a chart's dates: 20 shares bought for 2,000 with a deposit of [paidIn], so
 * that some of the price can be owed.
 */
class GrowthBetweenChartDatesTest {
    private val today = DateUtils().date
    private val opened = today.minusMonths(12)
    private val between = today.minusMonths(6).withDayOfMonth(17)
    private val share = Asset(code = "SHARE", id = "SHARE-id", market = Market("US"))
    private val portfolio = Portfolio(id = "gap", code = "GAP", currency = USD, base = USD, owner = owner)
    private var closes: (LocalDate) -> String? = { "100" }
    private var paidIn = "2000"
    private var later = emptyList<Trn>()
    private val priceService =
        mock<PriceService> {
            on { getBulkPrices(any(), any()) } doAnswer { asked ->
                BulkPriceResponse(
                    closes =
                        asked.getArgument<BulkPriceRequest>(0).dates.associateWith { day ->
                            listOfNotNull(closes(LocalDate.parse(day))?.let { share.id to BigDecimal(it) }).toMap()
                        }
                )
            }
        }
    private val service =
        performanceService(
            trnService =
                mock<TrnService> {
                    on { query(any<Portfolio>(), any()) } doAnswer {
                        TrnResponse(
                            listOf(trn(TrnType.DEPOSIT, usdCashBalance, paidIn), trn(TrnType.BUY, share, "2000")) +
                                later
                        )
                    }
                },
            accumulator =
                Accumulator(
                    CashAccumulator(CurrencyResolver()).let {
                        TrnBehaviourFactory(listOf(BuyBehaviour(), DepositBehaviour(it), WithdrawalBehaviour(it)))
                    }
                ),
            priceService = priceService,
            fxRateService = mock(),
            tokenService = mock<TokenService> { on { bearerToken } doReturn "token" },
            cacheService = MemoryCache()
        )

    @Test
    fun `should start growth on the first day with a known price, between the chart's dates`() {
        closes = {
            if (it < between) {
                null
            } else if (it < between.plusDays(3)) {
                "100"
            } else {
                "110"
            }
        }

        listOf(alone(), together(), alone(), together()).forEach { growth ->
            assertThat(growth.filterKeys { it < between }.values).containsOnlyNulls()
            assertThat(growth[between]).isEqualByComparingTo("1000")
            assertThat(growth[today]).isEqualByComparingTo("1100")
        }
    }

    @Test
    fun `should not know growth once the value fell below zero between the chart's dates`() {
        paidIn = "1000"
        closes = { if (it in between..between.plusDays(2)) "40" else "100" }

        listOf(alone(), together(), alone(), together()).forEach { growth ->
            assertThat(growth[today]).isNull()
            assertThat(growth[between.withDayOfMonth(1)]).isEqualByComparingTo("1000")
            assertThat(growth).doesNotContainKey(between.plusDays(1))
        }
    }

    @Test
    fun `should value a deposit on a day without a price at the last one known, between the chart's dates`() {
        closes = {
            if (it == between) {
                null
            } else if (it == between.minusDays(1)) {
                "150"
            } else {
                "100"
            }
        }
        later = listOf(trn(TrnType.DEPOSIT, usdCashBalance, "3000").copy(tradeDate = between))

        // 2,000 grew to 3,000 before the deposit, and 6,000 fell to 5,000 after it.
        listOf(alone(), together()).forEach { growth ->
            assertThat(growth[today]).isEqualByComparingTo("1250")
        }
    }

    @Test
    fun `should ask for the prices of the chart's dates alone when nothing is owed`() {
        alone()

        verify(priceService, times(1)).getBulkPrices(any(), any())
    }

    @Test
    fun `should not ask again for the days it looked into`() {
        paidIn = "1000"
        val first = alone()

        assertThat(alone()).isEqualTo(first)
        verify(priceService, times(2)).getBulkPrices(any(), any())
    }

    private fun alone() =
        service
            .calculate(portfolio, 12)
            .data.series
            .associate { it.date to it.growthOf1000 }

    private fun together() =
        service
            .aggregate(listOf(portfolio), 12, USD)
            .data.series
            .associate { it.date to it.growthOf1000 }

    private fun trn(
        type: TrnType,
        asset: Asset,
        amount: String
    ) = Trn(
        trnType = type,
        asset = asset,
        tradeDate = opened,
        quantity = if (type == TrnType.BUY) BigDecimal("20") else BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        cashAsset = usdCashBalance,
        cashCurrency = USD,
        cashAmount = if (type == TrnType.BUY) BigDecimal(amount).negate() else BigDecimal(amount),
        tradeCashRate = BigDecimal.ONE,
        portfolio = portfolio
    )

    private class MemoryCache : PerformanceCacheService {
        private val series = mutableMapOf<SeriesKey, List<CachedSnapshot>>()

        override fun findAllSnapshots(key: SeriesKey) = series[key].orEmpty()

        override fun findSnapshots(
            key: SeriesKey,
            dates: List<LocalDate>
        ) = findAllSnapshots(key).filter { it.valuationDate in dates }

        override fun storeSnapshots(
            key: SeriesKey,
            snapshots: List<CachedSnapshot>
        ) {
            series[key] = snapshots
        }

        override fun invalidateFrom(
            portfolioId: String,
            fromDate: LocalDate
        ) = Unit

        override fun invalidateOnDate(date: LocalDate) = Unit

        override fun invalidateFromDate(fromDate: LocalDate) = Unit

        override fun invalidatePortfolio(portfolioId: String) = Unit

        override fun isAvailable() = true
    }
}