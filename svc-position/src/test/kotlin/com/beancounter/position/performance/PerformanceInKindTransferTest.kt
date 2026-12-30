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
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.Constants.Companion.usdCashBalance
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CostAdjustBehaviour
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.ReduceBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.SplitBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.data.Offset
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mock
import org.mockito.Mockito.lenient
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

/**
 * ADD and REDUCE move units into or out of a portfolio without cash (in-specie
 * transfers). TWR treats each as an external flow at the units' market value on the
 * trade date, so moving units between portfolios is neither return nor loss. Runs a
 * real [Accumulator] so quantities come from actual position state.
 *
 * A BUY or SELL with no cash asset settles outside the portfolio: the money never
 * passes through its cash, so the trade amount is an external flow too.
 */
@ExtendWith(MockitoExtension::class)
class PerformanceInKindTransferTest {
    @Mock
    private lateinit var trnService: TrnService

    @Mock
    private lateinit var priceService: PriceService

    @Mock
    private lateinit var fxRateService: FxService

    @Mock
    private lateinit var tokenService: TokenService

    private lateinit var performanceService: PerformanceService

    private val dateUtils = DateUtils()
    private val today = dateUtils.date
    private val fund = Asset(code = "FUND", id = "FUND-id", name = "Fund", market = Market("US", USD.code))
    private val portfolio =
        Portfolio(
            id = "in-kind-pf",
            code = "INKIND",
            name = "In kind",
            currency = USD,
            base = USD,
            owner = owner
        )

    @BeforeEach
    fun setup() {
        whenever(tokenService.bearerToken).thenReturn("test-token")
        val currencyResolver = CurrencyResolver()
        val cashAccumulator = CashAccumulator(currencyResolver)
        val accumulator =
            Accumulator(
                TrnBehaviourFactory(
                    listOf(
                        BuyBehaviour(currencyResolver),
                        CostAdjustBehaviour(currencyResolver),
                        ReduceBehaviour(currencyResolver),
                        SplitBehaviour(currencyResolver),
                        SellBehaviour(currencyResolver),
                        DepositBehaviour(cashAccumulator),
                        WithdrawalBehaviour(cashAccumulator)
                    )
                )
            )
        performanceService =
            performanceService(
                trnService = trnService,
                accumulator = accumulator,
                priceService = priceService,
                fxRateService = fxRateService,
                tokenService = tokenService
            )
        lenient().`when`(fxRateService.getBulkRates(any(), any())).thenReturn(BulkFxResponse(emptyMap()))
    }

    @Test
    fun `should treat units added in specie as money in at market value`() {
        // Carried over at their original cost of 5; worth 20 on the day they arrive.
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            inKind(TrnType.ADD, today.minusMonths(3), quantity = "10", price = "5")
        )
        givenPrices { "20" }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("1200")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
        assertThat(last.netContributions).isEqualByComparingTo("1200")
    }

    @Test
    fun `should value units added in specie before the window at the price and rate of that day`() {
        // Cost 5 each and worth 20 on the day they arrived, 14 months ago: before anything the chart shows.
        val nzFund =
            Asset(code = "NZFUND", id = "NZFUND-id", name = "NZ Fund", market = Market("NZX", currencyId = NZD.code))
        givenTrns(
            Trn(
                trnType = TrnType.ADD,
                asset = nzFund,
                tradeDate = today.minusMonths(14),
                quantity = BigDecimal("10"),
                price = BigDecimal("5"),
                tradeAmount = BigDecimal("50"),
                tradeCurrency = NZD,
                tradePortfolioRate = BigDecimal("0.6"),
                portfolio = portfolio
            )
        )
        whenever(priceService.getBulkPrices(any(), any())).thenAnswer { invocation ->
            val request = invocation.getArgument<BulkPriceRequest>(0)
            BulkPriceResponse(
                request.dates.associateWith { date ->
                    listOf(MarketData(asset = nzFund, priceDate = LocalDate.parse(date), close = BigDecimal("20")))
                }
            )
        }
        whenever(fxRateService.getBulkRates(any(), any())).thenAnswer { invocation ->
            val request = invocation.getArgument<BulkFxRequest>(0)
            BulkFxResponse(
                request.dates.associateWith {
                    FxPairResults(
                        request.pairs.associateWith { FxRate(from = NZD, to = USD, rate = BigDecimal("0.6")) }
                    )
                }
            )
        }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.netContributions).isEqualByComparingTo("120")
        assertThat(last.marketValue).isEqualByComparingTo("120")
    }

    @Test
    fun `should treat units reduced in specie as money out at market value`() {
        givenTrns(
            inKind(TrnType.ADD, today.minusMonths(14), quantity = "10", price = "20"),
            deposit(today.minusMonths(6), "1000"),
            inKind(TrnType.REDUCE, today.minusMonths(2), quantity = "10", price = "0")
        )
        givenPrices { "20" }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("1000")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
        assertThat(last.netContributions).isEqualByComparingTo("1000")
    }

    /** Ten units held, worth 1,000; then 100 more bought for 10,030, the cash coming from a funding portfolio. */
    private fun purchaseFundedOn(
        settled: LocalDate,
        bought: LocalDate = today.minusMonths(3),
        legStatus: TrnStatus = TrnStatus.SETTLED
    ): List<PerformanceDataPoint> {
        val purchase =
            trade(TrnType.BUY, bought, quantity = "100", price = "100.30", settledInPortfolio = true)
                .copy(callerRef = CallerRef("BC", "", "purchase-1"))
        val leg =
            deposit(bought, "10030").copy(
                settleDate = settled,
                callerRef = CallerRef(CallerRef.AUTO_SETTLE, "purchase-1", "leg-1"),
                status = legStatus
            )
        givenTrns(inKind(TrnType.ADD, today.minusMonths(6), quantity = "10", price = "100"), purchase, leg)
        givenPrices { "100" }
        return performanceService.calculate(portfolio, 12).data.series
    }

    @Test
    fun `should charge the cost of a purchase to the money that came in for it too`() {
        val last = purchaseFundedOn(today.minusMonths(3)).last()

        assertThat(last.marketValue).isEqualByComparingTo("11000")
        assertThat(last.growthOf1000?.toDouble()).isCloseTo(997.28, Offset.offset(0.001))
    }

    @Test
    fun `should value a purchase that has not settled with the cash that paid for it`() {
        // Bought on the last of a month and settled on the 2nd: the portfolio is valued on the 1st between.
        val firstOfMonth = today.minusMonths(3).withDayOfMonth(1)
        val series = purchaseFundedOn(settled = firstOfMonth.plusDays(1), bought = firstOfMonth.minusDays(1))

        val between = series.single { it.date == firstOfMonth }
        assertThat(between.marketValue).isEqualByComparingTo("11000")
        assertThat(between.growthOf1000?.toDouble()).isCloseTo(997.28, Offset.offset(0.001))
        assertThat(series.last().growthOf1000).isEqualByComparingTo(between.growthOf1000)
    }

    @Test
    fun `should not count the cash of a purchase that is only proposed`() {
        // The purchase is settled and its cash is not: the portfolio still owes 10,030.
        val last = purchaseFundedOn(today.minusMonths(3).plusDays(2), legStatus = TrnStatus.PROPOSED).last()

        assertThat(last.marketValue).isEqualByComparingTo("970")
        assertThat(last.netContributions).isEqualByComparingTo("1000")
    }

    @Test
    fun `should not take a cost adjustment for money in or out`() {
        // It restates what the units cost. No money or units moved, so growth does not move either.
        givenTrns(
            inKind(TrnType.ADD, today.minusMonths(6), quantity = "10", price = "20"),
            inKind(
                TrnType.COST_ADJUST,
                today.minusMonths(3),
                quantity = "0",
                price = "0"
            ).copy(tradeAmount = BigDecimal("-50"))
        )
        givenPrices { "20" }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("200")
        assertThat(last.netContributions).isEqualByComparingTo("200")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
    }

    @Test
    fun `should count price movement after an in-specie add as return`() {
        val arrived = today.minusMonths(3)
        givenTrns(inKind(TrnType.ADD, arrived, quantity = "10", price = "5"))
        givenPrices { date -> if (date.isAfter(arrived)) "30" else "20" }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("300")
        assertThat(last.cumulativeReturn?.toDouble()).isCloseTo(0.5, Offset.offset(0.0001))
        assertThat(last.netContributions).isEqualByComparingTo("200")
    }

    @Test
    fun `should not know what units came to that moved in or out without ever having a price`() {
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            inKind(TrnType.ADD, today.minusMonths(4), quantity = "10", price = "20"),
            inKind(TrnType.REDUCE, today.minusMonths(2), quantity = "10", price = "0")
        )
        lenient().`when`(priceService.getBulkPrices(any(), any())).thenReturn(BulkPriceResponse(emptyMap()))

        val series = performanceService.calculate(portfolio, 12).data.series

        // What they cost says nothing of what they were worth.
        assertThat(series.last { it.date < today.minusMonths(4) }.netContributions).isEqualByComparingTo("1000")
        assertThat(series.last().marketValue).isEqualByComparingTo("1000")
        assertThat(series.last().netContributions).isNull()
        assertThat(series.last().cumulativeReturn).isNull()
    }

    @Test
    fun `should not value units moved in at the price of another day`() {
        val arrived = today.minusMonths(3)
        givenTrns(
            trade(TrnType.BUY, today.minusMonths(6), quantity = "10", price = "20"),
            inKind(TrnType.ADD, arrived, quantity = "10", price = "20")
        )
        lenient().`when`(priceService.getBulkPrices(any(), any())).thenAnswer { invocation ->
            val dates = invocation.getArgument<BulkPriceRequest>(0).dates.filter { it != arrived.toString() }
            BulkPriceResponse(closes = dates.associateWith { mapOf(fund.id to BigDecimal("30")) })
        }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("600")
        assertThat(last.netContributions).isNull()
        assertThat(last.growthOf1000).isNull()
    }

    @Test
    fun `should leave units moved in without an amount out of growth, and what they later leave at`() {
        // What they cost is not known, so growth measures the other holdings alone, on every day.
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            inKind(TrnType.ADD, today.minusMonths(4), quantity = "10", price = "0"),
            inKind(TrnType.REDUCE, today.minusMonths(2), quantity = "10", price = "30")
        )
        lenient().`when`(priceService.getBulkPrices(any(), any())).thenReturn(BulkPriceResponse(emptyMap()))

        val data = performanceService.calculate(portfolio, 12).data

        assertThat(data.leftOut.map { it.reason }).containsExactly(LeftOut.Reason.NO_COST)
        assertThat(data.series.last().netContributions).isEqualByComparingTo("1000")
        assertThat(data.series.last().cumulativeReturn).isEqualByComparingTo("0")
    }

    @Test
    fun `should add no flow for an in-specie trn that moves no units`() {
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            inKind(TrnType.ADD, today.minusMonths(2), quantity = "0", price = "0").copy(tradeAmount = BigDecimal("300"))
        )
        lenient().`when`(priceService.getBulkPrices(any(), any())).thenReturn(BulkPriceResponse(emptyMap()))

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.netContributions).isEqualByComparingTo("1000")
    }

    @Test
    fun `should treat a buy settled outside the portfolio as money in`() {
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            trade(TrnType.BUY, today.minusMonths(3), quantity = "10", price = "20")
        )
        givenPrices { "20" }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("1200")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
        assertThat(last.netContributions).isEqualByComparingTo("1200")
    }

    @ParameterizedTest
    @CsvSource("BUY, 3, false", "BUY, 3, true", "BUY, 12, false", "ADD, 3, false", "ADD, 12, false")
    fun `should not know the growth of units that were the first holding and cost nothing`(
        type: TrnType,
        monthsAgo: Long,
        settledInPortfolio: Boolean
    ) {
        val date = today.minusMonths(monthsAgo)
        givenTrns(trade(type, date, quantity = "10", price = "0", settledInPortfolio = settledInPortfolio))
        givenPrices { "20" }

        val series = performanceService.calculate(portfolio, 12).data.series
        val combined = performanceService.aggregate(listOf(portfolio), 12, USD).data.series

        assertThat(series.last().marketValue).isEqualByComparingTo("200")
        assertThat(series.last().growthOf1000).isNull()
        assertThat(combined.last().growthOf1000).isNull()
    }

    @Test
    fun `should not draw a chart differently for an entry that is ignored`() {
        val bought = trade(TrnType.BUY, today.minusMonths(3), quantity = "10", price = "20")
        val ignored = trade(TrnType.IGNORE, today.minusMonths(5), quantity = "7", price = "20")
        givenPrices { "20" }

        val charts =
            listOf(arrayOf(bought), arrayOf(ignored, bought)).map {
                givenTrns(*it)
                performanceService.calculate(portfolio, 12).data
            }

        assertThat(charts.last()).isEqualTo(charts.first())
    }

    @Test
    fun `should keep the realised gain when sale proceeds settle outside the portfolio`() {
        val sold = today.minusMonths(2)
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            trade(TrnType.BUY, today.minusMonths(5), quantity = "10", price = "20", settledInPortfolio = true),
            // Bought at 20, sold at 30: a 100 gain on 1000. The 300 proceeds leave the portfolio.
            trade(TrnType.SELL, sold, quantity = "10", price = "30")
        )
        givenPrices { date -> if (date.isBefore(sold)) "20" else "30" }

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("800")
        assertThat(last.cumulativeReturn?.toDouble()).isCloseTo(0.1, Offset.offset(0.0001))
        assertThat(last.netContributions).isEqualByComparingTo("700")
    }

    @Test
    fun `should not read a split as growth`() {
        // 10 shares at 100 become 100 at 10. The price history is on today's basis: 10 throughout.
        val exDate = today.minusMonths(2)
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            trade(TrnType.BUY, today.minusMonths(5), quantity = "10", price = "100", settledInPortfolio = true),
            trade(TrnType.SPLIT, exDate, quantity = "10", price = "0"),
            // Bought on the split's own day, already in new shares.
            inKind(TrnType.ADD, exDate, quantity = "50", price = "10")
        )
        val requests = mutableListOf<BulkPriceRequest>()
        whenever(priceService.getBulkPrices(any(), any())).thenAnswer { invocation ->
            val dates = invocation.getArgument<BulkPriceRequest>(0).also(requests::add).dates
            BulkPriceResponse(
                dates.associateWith {
                    listOf(MarketData(asset = fund, priceDate = LocalDate.parse(it), close = BigDecimal.TEN))
                },
                dates.filter { it < exDate.toString() }.associateWith { mapOf(fund.id to BigDecimal.TEN) }
            )
        }

        val series = performanceService.calculate(portfolio, 12).data.series

        assertThat(series.map { it.growthOf1000?.toDouble() }).allSatisfy { assertThat(it).isEqualTo(1000.0) }
        assertThat(series.last().marketValue).isEqualByComparingTo("1500")
        assertThat(requests.single().splits).isEqualTo(mapOf(fund.id to listOf(SplitEvent(exDate, BigDecimal.TEN))))
    }

    private fun givenTrns(vararg trns: Trn) {
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY)))
            .thenReturn(TrnResponse(trns.sortedBy { it.tradeDate }))
    }

    private fun givenPrices(closeOn: (LocalDate) -> String) {
        lenient().`when`(priceService.getBulkPrices(any(), any())).thenAnswer { invocation ->
            val request = invocation.getArgument<BulkPriceRequest>(0)
            BulkPriceResponse(
                request.dates.associateWith { date ->
                    val priceDate = LocalDate.parse(date)
                    listOf(MarketData(asset = fund, priceDate = priceDate, close = BigDecimal(closeOn(priceDate))))
                }
            )
        }
    }

    private fun deposit(
        date: LocalDate,
        amount: String
    ) = Trn(
        trnType = TrnType.DEPOSIT,
        asset = usdCashBalance,
        tradeDate = date,
        quantity = BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        cashAmount = BigDecimal(amount),
        cashCurrency = USD,
        tradeCurrency = USD,
        portfolio = portfolio
    )

    private fun inKind(
        trnType: TrnType,
        date: LocalDate,
        quantity: String,
        price: String
    ) = Trn(
        trnType = trnType,
        asset = fund,
        tradeDate = date,
        quantity = BigDecimal(quantity),
        price = BigDecimal(price),
        tradeAmount = BigDecimal(quantity).multiply(BigDecimal(price)),
        tradeCurrency = USD,
        portfolio = portfolio
    )

    private fun trade(
        trnType: TrnType,
        date: LocalDate,
        quantity: String,
        price: String,
        settledInPortfolio: Boolean = false
    ): Trn {
        val amount = BigDecimal(quantity).multiply(BigDecimal(price))
        return Trn(
            trnType = trnType,
            asset = fund,
            tradeDate = date,
            quantity = BigDecimal(quantity),
            price = BigDecimal(price),
            tradeAmount = amount,
            cashAsset = if (settledInPortfolio) usdCashBalance else null,
            cashCurrency = USD,
            cashAmount = if (trnType == TrnType.BUY) amount.negate() else amount,
            tradeCurrency = USD,
            tradeCashRate = BigDecimal.ONE,
            portfolio = portfolio
        )
    }
}