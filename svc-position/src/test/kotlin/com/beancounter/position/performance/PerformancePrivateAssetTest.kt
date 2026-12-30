package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.PerformanceDataPoint
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.LeftOut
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
import com.beancounter.position.accumulation.BalanceBehaviour
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DeductionBehaviour
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.DividendBehaviour
import com.beancounter.position.accumulation.ExpenseBehaviour
import com.beancounter.position.accumulation.IncomeBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.data.Offset
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
import org.mockito.Mockito.lenient
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

/**
 * PRIVATE-market assets in time-weighted return. Runs a real [Accumulator] so cash legs,
 * BALANCE cost basis and market values come from actual position state, not mocks.
 *
 * - PRIVATE assets are out of TWR unless [Asset.includeInPerformance] is set. Money moved
 *   into or out of an excluded asset crosses the TWR boundary, so it is an external flow.
 * - A BALANCE snapshot on an included asset is return beyond the money recorded since the
 *   one before, which is an external flow.
 */
@ExtendWith(MockitoExtension::class)
class PerformancePrivateAssetTest {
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
    private val privateMarket = Market("PRIVATE", USD.code)
    private val portfolio =
        Portfolio(
            id = "private-pf",
            code = "PRIV",
            name = "Private",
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
                        DepositBehaviour(cashAccumulator),
                        WithdrawalBehaviour(cashAccumulator),
                        BalanceBehaviour(currencyResolver),
                        DividendBehaviour(currencyResolver),
                        IncomeBehaviour(currencyResolver),
                        ExpenseBehaviour(currencyResolver),
                        DeductionBehaviour(cashAccumulator)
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
    fun `should leave a private asset out of TWR by default`() {
        val unlisted = privateAsset("UNLISTED", category = "Equity")
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            buy(unlisted, today.minusMonths(3), "400")
        )
        // Revalued to double its cost: must not surface as return.
        givenPrices(unlisted to "800")

        val result = performanceService.calculate(portfolio, 12)

        val last = result.data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("600")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
        assertThat(last.netContributions).isEqualByComparingTo("600")
    }

    @Test
    fun `should treat a dividend from an excluded asset as money in, not TWR dividends`() {
        val unlisted = privateAsset("UNLISTED", category = "Equity")
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            buy(unlisted, today.minusMonths(3), "400"),
            dividend(unlisted, today.minusMonths(1), "50")
        )

        val result = performanceService.calculate(portfolio, 12)

        val last = result.data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("650")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
        assertThat(last.cumulativeDividends).isEqualByComparingTo("0")
    }

    @Test
    fun `should value an opted-in private asset at its latest price`() {
        val unlisted = privateAsset("UNLISTED", category = "Equity", included = true)
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            buy(unlisted, today.minusMonths(3), "400")
        )
        givenPrices(unlisted to "800")

        val result = performanceService.calculate(portfolio, 12)

        val last = result.data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("1400")
        assertThat(last.cumulativeReturn?.toDouble()).isCloseTo(0.4, Offset.offset(0.0001))
        assertThat(last.netContributions).isEqualByComparingTo("1000")
    }

    @Test
    fun `should leave an unflagged BALANCE pension out of TWR`() {
        val pension = privateAsset("PENSION", category = "POLICY")
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            balance(pension, today.minusMonths(14), "10000"),
            balance(pension, today.minusMonths(2), "11200", contribution = "1000")
        )
        givenPrices(pension to "1")

        val result = performanceService.calculate(portfolio, 12)

        val last = result.data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("1000")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
    }

    @Test
    fun `should count only interest as return on an opted-in BALANCE pension`() {
        val pension = privateAsset("PENSION", category = "POLICY", included = true)
        givenTrns(
            balance(pension, today.minusMonths(14), "10000"),
            // 1000 recorded as paid in since the last balance; the other 200 is interest.
            buy(pension, today.minusMonths(4), "1000").copy(
                trnType = TrnType.ADD,
                quantity = BigDecimal("1000"),
                cashAsset = null
            ),
            balance(pension, today.minusMonths(2), "11200")
        )
        givenPrices(pension to "1")

        val result = performanceService.calculate(portfolio, 12)

        val last = result.data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("11200")
        assertThat(last.cumulativeReturn?.toDouble()).isCloseTo(200.0 / 11000, Offset.offset(0.0001))
        assertThat(last.netContributions).isEqualByComparingTo("11000")
    }

    @Test
    fun `should measure what a balance gained against the money recorded that day too`() {
        val pension = privateAsset("PENSION", category = "POLICY", included = true)
        val stated = today.minusMonths(2)
        givenTrns(
            balance(pension, today.minusMonths(14), "10000"),
            buy(pension, stated, "5000").copy(
                trnType = TrnType.ADD,
                quantity = BigDecimal("5000"),
                cashAsset = null
            ),
            balance(pension, stated, "20000")
        )
        givenPrices(pension to "1")

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.growthOf1000?.toDouble()).isCloseTo(1333.33, Offset.offset(0.01))
        assertThat(last.netContributions).isEqualByComparingTo("15000")
    }

    @Test
    fun `should measure what a balance gained against money that came from the portfolio's own cash too`() {
        val pension = privateAsset("PENSION", category = "POLICY", included = true)
        val stated = today.minusMonths(2)
        givenTrns(
            deposit(today.minusMonths(6), "40000"),
            deposit(stated, "10000"),
            buy(pension, stated, "50000").copy(quantity = BigDecimal("50000")),
            balance(pension, stated, "400000")
        )
        givenPrices(pension to "1")

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.growthOf1000).isEqualByComparingTo("8000")
    }

    @Test
    fun `should leave an opted-in pension out of growth when its balance changed with nothing recorded`() {
        val pension = privateAsset("PENSION", category = "POLICY", included = true)
        val share = privateAsset("SHARE", category = "Equity", included = true)
        givenTrns(
            balance(pension, today.minusMonths(14), "10000"),
            deposit(today.minusMonths(7), "1000"),
            buy(share, today.minusMonths(6), "1000"),
            balance(pension, today.minusMonths(2), "11200")
        )
        givenPrices(pension to "1", share to "1200")

        val data = performanceService.calculate(portfolio, 12).data

        assertThat(data.leftOut)
            .containsExactly(LeftOut(pension.id, pension.code, pension.name, LeftOut.Reason.NO_COST))
        val last = data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("12400")
        // 11,000 grew to 11,200 with the pension, and the share is worth what it was then.
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0.018182")
        assertThat(last.netContributions).isEqualByComparingTo("1000")
        // A day is told by what was entered up to it: before the balance changed, its cost was known.
        val before = data.series.last { it.date < today.minusMonths(7) }
        assertThat(before.marketValue).isEqualByComparingTo("10000")
        assertThat(before.netContributions).isEqualByComparingTo("10000")

        val together = performanceService.aggregate(listOf(portfolio), 12, USD).data
        assertThat(together.leftOut).isEqualTo(data.leftOut)
        assertThat(together.series.last().marketValue).isEqualByComparingTo("12400")
        assertThat(
            together.series.last().cumulativeReturn
        ).isCloseTo(BigDecimal("0.018182"), Offset.offset(BigDecimal("0.000001")))
        assertThat(together.series.last().investmentGain).isEqualByComparingTo("200")
    }

    @Test
    fun `should not know the growth of a portfolio with nothing left to measure it on`() {
        val pension = privateAsset("PENSION", category = "POLICY", included = true)
        givenTrns(
            balance(pension, today.minusMonths(14), "10000"),
            balance(pension, today.minusMonths(2), "11200")
        )
        givenPrices(pension to "1")

        val alone =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()
        val together = performanceService.aggregate(listOf(portfolio), 12, USD).data

        assertThat(alone.marketValue).isEqualByComparingTo("11200")
        assertThat(alone.cumulativeReturn).isNull()
        assertThat(together.series.last().marketValue).isEqualByComparingTo("11200")
        assertThat(
            listOf(together.series.last().cumulativeReturn, together.series.last().investmentGain, together.xirr)
        ).containsOnlyNulls()
    }

    @Test
    fun `should take cash paid into an account left out of growth as money taken out`() {
        val pension = privateAsset("PENSION", category = "POLICY", included = true)
        givenTrns(
            deposit(today.minusMonths(8), "1000"),
            balance(pension, today.minusMonths(7), "10000"),
            buy(pension, today.minusMonths(3), "400"),
            balance(pension, today.minusMonths(2), "11200"),
            balance(pension, today.minusMonths(1), "11300")
        )
        givenPrices(pension to "1")

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("11900")
        // 11,000 grew to 11,800 while the cost of the pension was known; the cash since then did not.
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0.072727")
        assertThat(last.netContributions).isEqualByComparingTo("600")
    }

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["DEPOSIT", "WITHDRAWAL"])
    fun `should not take money moved between the outside and an account growth leaves out for a flow`(type: TrnType) {
        val outside = privateAsset("OUTSIDE", category = "POLICY")
        val unknownCost = privateAsset("UNKNOWN", category = "POLICY", included = true)
        val moved = deposit(today.minusMonths(3), "60").copy(trnType = type)
        givenTrns(
            deposit(today.minusMonths(6), "300"),
            balance(outside, today.minusMonths(5), "1000"),
            balance(unknownCost, today.minusMonths(5), "1000"),
            moved.copy(asset = outside),
            moved.copy(asset = outside, cashAsset = outside),
            moved.copy(asset = unknownCost),
            balance(unknownCost, today.minusMonths(2), "2000"),
            balance(unknownCost, today.minusMonths(1), "2200")
        )
        givenPrices(outside to "1", unknownCost to "1")

        val alone =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()
        val together =
            performanceService
                .aggregate(listOf(portfolio), 12, USD)
                .data.series
                .last()

        // Until its cost was unknown the account was in: 1,300 and the 60 grew to 2,300. After that only cash is.
        val grown = if (type == TrnType.DEPOSIT) 1691.1765 else 1854.8387
        assertThat(listOf(alone.growthOf1000, together.growthOf1000)).allSatisfy {
            assertThat(it?.toDouble()).isCloseTo(grown, Offset.offset(0.001))
        }
        assertThat(listOf(alone.netContributions, together.netContributions)).allSatisfy {
            assertThat(it).isEqualByComparingTo("300")
        }
    }

    @Test
    fun `should keep a bank account in TWR and treat its BALANCE updates as flows`() {
        // ACCOUNT is cash-like: it stays in by default, and a restated balance is money
        // moved in or out, not return.
        val bank = privateAsset("BANK", category = "ACCOUNT")
        givenTrns(
            balance(bank, today.minusMonths(14), "5000"),
            balance(bank, today.minusMonths(2), "5600")
        )

        val result = performanceService.calculate(portfolio, 12)

        val last = result.data.series.last()
        assertThat(last.marketValue).isEqualByComparingTo("5600")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
        assertThat(last.netContributions).isEqualByComparingTo("5600")
    }

    /** A flat bought for 400 out of 1,000 paid in and still worth it, with 50 of rent and 20 of costs since. */
    private fun rented(
        flat: Asset,
        cashAsset: Asset?
    ): PerformanceDataPoint {
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            buy(flat, today.minusMonths(3), "400"),
            onHolding(TrnType.INCOME, flat, "50", cashAsset),
            onHolding(TrnType.EXPENSE, flat, "12", cashAsset),
            onHolding(TrnType.DEDUCTION, flat, "8", cashAsset)
        )
        givenPrices(flat to "400")
        return performanceService
            .calculate(portfolio, 12)
            .data.series
            .last()
    }

    @Test
    fun `should count rent and costs of an opted-in flat as return`() {
        val last = rented(privateAsset("FLAT", category = "RE", included = true), usdCashBalance)

        assertThat(last.marketValue).isEqualByComparingTo("1030")
        assertThat(last.netContributions).isEqualByComparingTo("1000")
        assertThat(last.cumulativeReturn?.toDouble()).isCloseTo(0.03, Offset.offset(0.0001))
    }

    @Test
    fun `should count rent and costs of an opted-in flat as return when no cash account is named`() {
        val last = rented(privateAsset("FLAT", category = "RE", included = true), null)

        assertThat(last.marketValue).isEqualByComparingTo("1000")
        assertThat(last.netContributions).isEqualByComparingTo("970")
        assertThat(last.cumulativeReturn?.toDouble()).isCloseTo(0.03, Offset.offset(0.0001))
    }

    @Test
    fun `should keep rent and costs of a flat outside growth as money in and out`() {
        val last = rented(privateAsset("FLAT", category = "RE"), usdCashBalance)

        assertThat(last.marketValue).isEqualByComparingTo("630")
        assertThat(last.netContributions).isEqualByComparingTo("630")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
    }

    @Test
    fun `should leave out rent and costs that touch nothing growth measures`() {
        val last = rented(privateAsset("FLAT", category = "RE"), null)

        assertThat(last.marketValue).isEqualByComparingTo("600")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0")
    }

    @Test
    fun `should count interest on cash as return, and a tax on it as money out`() {
        givenTrns(
            deposit(today.minusMonths(6), "1000"),
            deposit(today.minusMonths(1), "300").copy(trnType = TrnType.INCOME, cashAsset = usdCashBalance),
            deposit(today.minusDays(9), "130").copy(trnType = TrnType.DEDUCTION, cashAsset = usdCashBalance)
        )

        val last =
            performanceService
                .calculate(portfolio, 12)
                .data.series
                .last()

        assertThat(last.marketValue).isEqualByComparingTo("1170")
        assertThat(last.netContributions).isEqualByComparingTo("870")
        assertThat(last.cumulativeDividends).isEqualByComparingTo("0")
        assertThat(last.cumulativeIncome).isEqualByComparingTo("300")
        assertThat(last.cumulativeReturn).isEqualByComparingTo("0.3")
    }

    /** An [amount] of income or cost recorded on [asset] a month ago, through [cashAsset] if any. */
    private fun onHolding(
        type: TrnType,
        asset: Asset,
        amount: String,
        cashAsset: Asset?
    ) = dividend(asset, today.minusMonths(1), amount).copy(
        trnType = type,
        quantity = BigDecimal(amount),
        cashAsset = cashAsset,
        cashAmount = if (type == TrnType.INCOME) BigDecimal(amount) else BigDecimal(amount).negate()
    )

    private fun privateAsset(
        code: String,
        category: String,
        included: Boolean = false
    ) = Asset(
        code = code,
        id = "$code-id",
        name = code,
        market = privateMarket,
        category = category,
        includeInPerformance = included
    )

    private fun givenTrns(vararg trns: Trn) {
        whenever(trnService.query(any<Portfolio>(), eq(DateUtils.TODAY)))
            .thenReturn(TrnResponse(trns.sortedBy { it.tradeDate }))
    }

    /** Every requested asset gets the same close on every requested date. */
    private fun givenPrices(vararg closes: Pair<Asset, String>) {
        lenient().`when`(priceService.getBulkPrices(any(), any())).thenAnswer { invocation ->
            val request = invocation.getArgument<BulkPriceRequest>(0)
            BulkPriceResponse(
                request.dates.associateWith { date ->
                    closes.map { (asset, close) ->
                        MarketData(asset = asset, priceDate = LocalDate.parse(date), close = BigDecimal(close))
                    }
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

    private fun buy(
        asset: Asset,
        date: LocalDate,
        amount: String
    ) = Trn(
        trnType = TrnType.BUY,
        asset = asset,
        tradeDate = date,
        quantity = BigDecimal.ONE,
        price = BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        cashAsset = usdCashBalance,
        cashCurrency = USD,
        cashAmount = BigDecimal(amount).negate(),
        tradeCurrency = USD,
        tradeCashRate = BigDecimal.ONE,
        portfolio = portfolio
    )

    private fun dividend(
        asset: Asset,
        date: LocalDate,
        amount: String
    ) = Trn(
        trnType = TrnType.DIVI,
        asset = asset,
        tradeDate = date,
        quantity = BigDecimal.ZERO,
        tradeAmount = BigDecimal(amount),
        cashAsset = usdCashBalance,
        cashCurrency = USD,
        cashAmount = BigDecimal(amount),
        tradeCurrency = USD,
        tradeCashRate = BigDecimal.ONE,
        portfolio = portfolio
    )

    private fun balance(
        asset: Asset,
        date: LocalDate,
        amount: String,
        contribution: String? = null
    ) = Trn(
        trnType = TrnType.BALANCE,
        asset = asset,
        tradeDate = date,
        quantity = BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        portfolio = portfolio
    ).apply { this.contribution = contribution?.let { BigDecimal(it) } }
}