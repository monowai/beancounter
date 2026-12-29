package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Every currency a performance pass holds is converted to portfolio currency at a
 * fetched rate. Without one the day is not known, so the pass must ask for the rate of
 * each cash currency as well as each trade currency.
 */
@ExtendWith(MockitoExtension::class)
class PerformanceFxRateTest {
    @Mock
    private lateinit var trnService: TrnService

    @Mock
    private lateinit var priceService: PriceService

    @Mock
    private lateinit var fxRateService: FxService

    @Mock
    private lateinit var tokenService: TokenService

    private lateinit var performanceService: PerformanceService

    private val today = DateUtils().date
    private val fund = Asset(code = "FUND", id = "FUND-id", name = "Fund", market = Market("US", currencyId = USD.code))
    private val nzdCash =
        Asset(
            code = "NZD BALANCE",
            id = "NZD-BALANCE-id",
            name = "NZD Balance",
            market = Market("CASH", currencyId = NZD.code),
            priceSymbol = NZD.code,
            category = "CASH"
        )
    private val portfolio =
        Portfolio(id = "fx-pf", code = "FXPF", name = "FX", currency = USD, base = USD, owner = owner)

    @BeforeEach
    fun setup() {
        whenever(tokenService.bearerToken).thenReturn("test-token")
        val currencyResolver = CurrencyResolver()
        val cashAccumulator = CashAccumulator(currencyResolver)
        performanceService =
            performanceService(
                trnService = trnService,
                accumulator =
                    Accumulator(
                        TrnBehaviourFactory(
                            listOf(
                                BuyBehaviour(currencyResolver),
                                SellBehaviour(currencyResolver),
                                DepositBehaviour(cashAccumulator),
                                WithdrawalBehaviour(cashAccumulator)
                            )
                        )
                    ),
                priceService = priceService,
                fxRateService = fxRateService,
                tokenService = tokenService
            )
    }

    private fun stubPrices() {
        whenever(priceService.getBulkPrices(any(), any())).thenAnswer { invocation ->
            val request = invocation.getArgument<BulkPriceRequest>(0)
            BulkPriceResponse(
                request.dates.associateWith { date ->
                    listOf(MarketData(asset = fund, priceDate = LocalDate.parse(date), close = BigDecimal("20")))
                }
            )
        }
    }

    /** Answers only the pairs asked for, on a day that [hasRate], at 0.6 USD per NZD. */
    private fun stubRates(hasRate: (LocalDate) -> Boolean = { true }) {
        whenever(fxRateService.getBulkRates(any(), any())).thenAnswer { invocation ->
            val request = invocation.getArgument<BulkFxRequest>(0)
            BulkFxResponse(
                request.dates.filter { hasRate(LocalDate.parse(it)) }.associateWith {
                    FxPairResults(
                        request.pairs
                            .filter { pair -> pair == IsoCurrencyPair(NZD.code, USD.code) }
                            .associateWith { FxRate(from = NZD, to = USD, rate = BigDecimal("0.6")) }
                    )
                }
            )
        }
    }

    @Test
    fun `should have no growth only on a day an overdrawn account has no rate`() {
        val paidFromOutside =
            buyFromNzdCash(today.minusMonths(5)).copy(
                id = "outside",
                cashAsset = null,
                cashCurrency = null,
                cashAmount = BigDecimal.ZERO,
                tradePortfolioRate = BigDecimal.ONE
            )
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY)))
            .thenReturn(TrnResponse(listOf(paidFromOutside, buyFromNzdCash(today.minusMonths(3)))))
        stubPrices()
        stubRates { it != today }

        val series = performanceService.calculate(portfolio, 12).data.series

        assertThat(listOf(series.last().marketValue, series.last().growthOf1000)).containsOnlyNulls()
        assertThat(series.dropLast(1).map { it.growthOf1000 }).isNotEmpty().doesNotContainNull()
    }

    @Test
    fun `should value cash in a currency no trade is in at the fetched rate`() {
        // A USD fund bought from NZD cash: 200 USD paid with 300 NZD.
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY)))
            .thenReturn(TrnResponse(listOf(buyFromNzdCash(today.minusMonths(3)))))
        stubPrices()
        stubRates()

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        // 10 units at 20 USD, less 300 NZD at 0.6.
        assertThat(last.marketValue).isEqualByComparingTo("20")
    }

    @Test
    fun `should leave out of growth what was bought at a rate that is not known, and name it`() {
        // Bought for 200 NZD paid from outside: how many USD that was is not known.
        val unrated =
            buyFromNzdCash(today.minusMonths(3)).copy(
                cashAsset = null,
                cashCurrency = null,
                tradeCurrency = NZD,
                tradePortfolioRate = BigDecimal.ZERO
            )
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY))).thenReturn(TrnResponse(listOf(unrated)))
        whenever(priceService.getBulkPrices(any(), any())).thenReturn(BulkPriceResponse())
        whenever(fxRateService.getBulkRates(any(), any())).thenReturn(BulkFxResponse())

        val data = performanceService.calculate(portfolio, 12).data

        assertThat(data.leftOut).containsExactly(LeftOut.of(fund, LeftOut.Reason.NO_COST))
        // It is all there is, so nothing is known to have been paid in: that is not 0.
        assertThat(data.series.map { it.netContributions }).isNotEmpty().containsOnlyNulls()
        val together = performanceService.aggregate(listOf(portfolio), 12, USD).data.series
        assertThat(together.flatMap { listOf(it.netContributions, it.lifetimeContributions) }).containsOnlyNulls()
        // Nor what it earned.
        assertThat(data.series.flatMap { listOf(it.cumulativeIncome, it.cumulativeDividends) }).containsOnlyNulls()
        assertThat(together.flatMap { listOf(it.cumulativeIncome, it.cumulativeDividends) }).containsOnlyNulls()
        assertThat(data.series.last().growthOf1000).isNull()
    }

    @Test
    fun `should know growth until the day of a sale at a rate that is not known, and leave nothing out`() {
        val bought =
            buyFromNzdCash(today.minusMonths(5)).copy(
                id = "bought",
                cashAsset = null,
                cashCurrency = null,
                cashAmount = BigDecimal.ZERO,
                tradePortfolioRate = BigDecimal.ONE
            )
        val sold =
            bought.copy(
                id = "sold",
                trnType = TrnType.SELL,
                tradeDate = today.minusMonths(2),
                quantity = BigDecimal("4"),
                tradeCurrency = NZD,
                tradePortfolioRate = BigDecimal.ZERO
            )
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY))).thenReturn(TrnResponse(listOf(bought, sold)))
        stubPrices()
        stubRates()

        val together = performanceService.aggregate(listOf(portfolio), 12, USD).data
        val alone = performanceService.calculate(portfolio, 12).data

        assertThat(alone.leftOut + together.leftOut).isEmpty()
        listOf(
            alone.series.map { it.date to it.growthOf1000 },
            together.series.map { it.date to it.growthOf1000 }
        ).forEach { growth ->
            val (before, since) = growth.partition { (day) -> day < sold.tradeDate }
            assertThat(before.map { it.second }).isNotEmpty().allSatisfy { assertThat(it).isEqualByComparingTo("1000") }
            assertThat(since.map { it.second }).isNotEmpty().containsOnlyNulls()
        }
    }

    @Test
    fun `should not know what was paid in, nor the growth, from a deposit that kept no rate`() {
        val deposit =
            Trn(
                trnType = TrnType.DEPOSIT,
                asset = nzdCash,
                tradeDate = today.minusMonths(3),
                quantity = BigDecimal("200"),
                tradeAmount = BigDecimal("200"),
                tradeCurrency = NZD,
                tradePortfolioRate = BigDecimal.ZERO,
                portfolio = portfolio
            )
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY))).thenReturn(TrnResponse(listOf(deposit)))
        whenever(fxRateService.getBulkRates(any(), any())).thenReturn(BulkFxResponse())

        val series = performanceService.calculate(portfolio, 12).data.series

        assertThat(series.first().netContributions).isEqualByComparingTo("0")
        assertThat(series.last().netContributions).isNull()
        assertThat(series.last().growthOf1000).isNull()
    }

    private fun buyFromNzdCash(date: LocalDate) =
        Trn(
            trnType = TrnType.BUY,
            asset = fund,
            tradeDate = date,
            quantity = BigDecimal.TEN,
            price = BigDecimal("20"),
            tradeAmount = BigDecimal("200"),
            cashAsset = nzdCash,
            cashCurrency = NZD,
            cashAmount = BigDecimal("-300"),
            tradeCurrency = USD,
            tradeCashRate = BigDecimal("1.5"),
            portfolio = portfolio
        )
}