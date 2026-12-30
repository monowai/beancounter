package com.beancounter.position.networth

import com.beancounter.auth.TokenService
import com.beancounter.client.Assets
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.NetWorth
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Crossing
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioBreakdown
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.PriceData
import com.beancounter.common.model.QuantityValues
import com.beancounter.common.model.Totals
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants
import com.beancounter.position.composite.AssetConfigClient
import com.beancounter.position.composite.PrivateAssetConfigDto
import com.beancounter.position.composite.SubAccountDto
import com.beancounter.position.utils.ConcurrencyProbe
import com.beancounter.position.utils.TestHelpers
import com.beancounter.position.valuation.AggregateValuationRequest
import com.beancounter.position.valuation.Valuation
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Unit tests for [NetWorthService] — the server-side port of bc-view's
 * useWealthSummary / useNetWorthData derivation.
 */
@ExtendWith(MockitoExtension::class)
class NetWorthServiceTest {
    @Mock
    private lateinit var valuationService: Valuation

    @Mock
    private lateinit var assetConfigClient: AssetConfigClient

    @Mock
    private lateinit var fxService: FxService

    @Mock
    private lateinit var tokenService: TokenService

    @Mock
    private lateinit var priceService: PriceService

    @Mock
    private lateinit var assets: Assets

    private lateinit var netWorthService: NetWorthService

    private val usd = Currency("USD")
    private val asAt = "2024-01-15"
    private val token = "bearer"

    @BeforeEach
    fun setUp() {
        netWorthService =
            NetWorthService(
                valuationService,
                assetConfigClient,
                fxService,
                tokenService,
                HoldingsChange(priceService, fxService, tokenService, DateUtils()),
                assets
            )
    }

    @AfterEach
    fun clearCaller() = SecurityContextHolder.clearContext()

    @Test
    fun `should return zeros when there are no portfolios and no composite configs`() {
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(emptyList(), asAt, "SGD")

        assertThat(result.asAt).isEqualTo(asAt)
        assertThat(result.currency).isEqualTo("SGD")
        assertThat(result.totalValue).isEqualByComparingTo("0")
        assertThat(result.holdingsValue).isEqualByComparingTo("0")
        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("0")
        assertThat(result.healthcareReserve).isEqualByComparingTo("0")
        assertThat(result.gainOnDay).isEqualByComparingTo("0")
        assertThat(result.gainOnDayPercent).isNull()
        assertThat(result.portfolioCount).isZero()
        assertThat(result.classificationBreakdown).isEmpty()
        assertThat(result.portfolios).isEmpty()
        assertThat(result.flowsInOnDay).isEqualByComparingTo("0")
        assertThat(result.flowsOutOnDay).isEqualByComparingTo("0")
        assertThat(result.flowsOnDay).isEqualByComparingTo("0")
        verify(valuationService, never()).getAggregatedPositions(any())
        verify(fxService, never()).getRates(any(), any())
    }

    @Test
    fun `should total live aggregated holdings in the target currency`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "36000")
        val positions = positions(portfolio, "SGD", totalMarketValue = "37000")
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        // Live aggregated total wins over the persisted portfolio.marketValue.
        assertThat(result.holdingsValue).isEqualByComparingTo("37000")
        assertThat(result.totalValue).isEqualByComparingTo("37000")
        assertThat(result.portfolioCount).isEqualTo(1)
        verify(
            valuationService
        ).getAggregatedPositions(eq(AggregateValuationRequest(listOf(portfolio), asAt, true, "SGD", false)))
        verify(fxService, never()).getRates(any(), any())
    }

    @Test
    fun `should report today's external cash flows the aggregate carries, rounded to money`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "37000")
        val positions =
            positions(portfolio, "SGD", totalMarketValue = "37000").apply {
                crossings = moved("100.004", "-30.555")
            }
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.flowsInOnDay).isEqualByComparingTo("100.00")
        assertThat(result.flowsOutOnDay).isEqualByComparingTo("-30.56")
        assertThat(result.flowsOnDay).isEqualByComparingTo("69.44")
        verify(fxService, never()).getRates(any(), any())
    }

    private fun moved(vararg amounts: String): List<Crossing> =
        amounts.map {
            val money = BigDecimal(it)
            Crossing(TestHelpers.createTestAsset("USD", "CASH"), LocalDate.now(), money, isIn = money.signum() > 0)
        }

    @Test
    fun `should name an account whose balance was stated again today, and count its value`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "37000")
        val positions = positions(portfolio, "SGD", totalMarketValue = "37000", *shares(portfolio to "37000"))
        val restated = positions.positions.values.single()
        restated.restatedOnDay = true
        restated.getMoneyValues(Position.In.PORTFOLIO).gainOnDay = null
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        val named = LeftOut.ofChange(restated)
        assertThat(named.figures).containsExactly(LeftOut.Figure.CHANGE)
        assertThat(result.totalValue).isEqualByComparingTo("37000")
        assertThat(result.gainOnDay).isNull()
        assertThat(result.leftOut).containsExactly(named)
        assertThat(result.portfolios.single().value).isEqualByComparingTo("37000")
        assertThat(result.portfolios.single().leftOut).containsExactly(named)
    }

    @Test
    fun `should measure the day's change without a balance stated again today`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "37000", gainOnDay = "20")
        val positions = positions(portfolio, "SGD", totalMarketValue = "37000", *shares(portfolio to "36000"))
        positions.positions.values
            .single()
            .restatedOnDay = true
        val moved =
            position(TestHelpers.createTestAsset("moved"), portfolio, "SGD", marketValue = "1000").apply {
                quantityValues = QuantityValues(purchased = BigDecimal.ONE)
                getMoneyValues(Position.In.PORTFOLIO).gainOnDay = BigDecimal("20")
                portfolioBreakdown = listOf(PortfolioBreakdown("p1", "P1", "Portfolio p1", BigDecimal.ONE))
            }
        positions.add(moved)
        positions.totals.getValue(Position.In.PORTFOLIO).gainOnDayValue = BigDecimal("1000")
        stubAggregated(listOf(portfolio), positions, "SGD")
        val account = config("cpf", "SGD", SubAccountDto(code = "OA", balance = BigDecimal("500")))
        whenever(assetConfigClient.findAll()).thenReturn(listOf(account))

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.totalValue).isEqualByComparingTo("37500")
        assertThat(result.gainOnDayValue).isEqualByComparingTo("1500")
        assertThat(result.gainOnDayPercent).isEqualByComparingTo("1.35")
        val row = result.portfolios.single()
        assertThat(row.gainOnDayValue).isEqualByComparingTo("1000")
        assertThat(row.gainOnDayPercent).isEqualByComparingTo("2.04")
    }

    @Test
    fun `should convert today's cash flows when the aggregate reports in another currency`() {
        val portfolio = portfolio("p1", "USD", marketValue = "0")
        val positions =
            positions(portfolio, "USD", totalMarketValue = "0").apply {
                crossings = moved("100", "-10")
            }
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.flowsInOnDay).isEqualByComparingTo("128.00")
        assertThat(result.flowsOutOnDay).isEqualByComparingTo("-12.80")
        assertThat(result.flowsOnDay).isEqualByComparingTo("115.20")
    }

    @Test
    fun `should add standalone composite balances that have no parent position`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "37000")
        val positions = positions(portfolio, "SGD", totalMarketValue = "37000")
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(
                config(
                    "cpf-standalone",
                    "SGD",
                    SubAccountDto(code = "OA", balance = BigDecimal("60000")),
                    SubAccountDto(code = "SA", balance = BigDecimal("40000"))
                )
            )
        )

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("100000")
        assertThat(result.totalValue).isEqualByComparingTo("137000")
    }

    @Test
    fun `should subtract an overdrawn account that is kept outside the portfolios`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "37000")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "37000"), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(
                config("owing", "SGD", SubAccountDto(code = "OA", balance = BigDecimal("-500"))),
                config("saving", "SGD", SubAccountDto(code = "OA", balance = BigDecimal("200")))
            )
        )

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("-300")
        assertThat(result.totalValue).isEqualByComparingTo("36700")
    }

    @Test
    fun `should not add composite balances whose parent asset is held`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "276000")
        val cpfAsset =
            TestHelpers.createTestAsset("cpf-held").apply {
                reportCategory =
                    AssetCategory.REPORT_RETIREMENT_FUND
            }
        val cpfPosition = position(cpfAsset, portfolio, "SGD", marketValue = "276000")
        val positions = positions(portfolio, "SGD", totalMarketValue = "276000", cpfPosition)
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(
                config(
                    "cpf-held",
                    "SGD",
                    SubAccountDto(code = "OA", balance = BigDecimal("218000")),
                    SubAccountDto(code = "MA", balance = BigDecimal("58000"))
                )
            )
        )

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        // The parent position already carries the balance via CompositeValuation.
        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("0")
        assertThat(result.totalValue).isEqualByComparingTo("276000")
    }

    @Test
    fun `should count the outside balance of an account a portfolio states at zero`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1000")
        val empty = position(TestHelpers.createTestAsset("cpf-empty"), portfolio, "SGD", marketValue = "0")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1000", empty), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(config("cpf-empty", "SGD", SubAccountDto(code = "OA", balance = BigDecimal("4167"))))
        )

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("4167")
        assertThat(result.totalValue).isEqualByComparingTo("5167")
    }

    @Test
    fun `should report healthcare reserve without adding it to total value`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "363000")
        val positions = positions(portfolio, "SGD", totalMarketValue = "363000")
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(
                config(
                    "cpf-standalone",
                    "SGD",
                    SubAccountDto(code = "MA", balance = BigDecimal("58000")),
                    SubAccountDto(code = "OA", balance = BigDecimal.ZERO)
                )
            )
        )

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.healthcareReserve).isEqualByComparingTo("58000")
        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("0")
        assertThat(result.totalValue).isEqualByComparingTo("363000")
    }

    @Test
    fun `should convert composite balances using the config currency rate`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "0")
        val positions = positions(portfolio, "SGD", totalMarketValue = "0")
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(
                config(
                    "us-pension",
                    "USD",
                    SubAccountDto(code = "401K", balance = BigDecimal("1000")),
                    SubAccountDto(code = "MA", balance = BigDecimal("500"))
                )
            )
        )
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("1280.00")
        assertThat(result.healthcareReserve).isEqualByComparingTo("640.00")
        assertThat(result.totalValue).isEqualByComparingTo("1280.00")
        val captor = argumentCaptor<FxRequest>()
        verify(fxService).getRates(captor.capture(), eq(token))
        assertThat(captor.firstValue.rateDate).isEqualTo(asAt)
        assertThat(captor.firstValue.pairs).containsExactly(IsoCurrencyPair("USD", "SGD"))
    }

    @Test
    fun `should count what has an fx rate and name the account that has none`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "700")
        val positions = positions(portfolio, "SGD", totalMarketValue = "700", *shares(portfolio to "700"))
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(config("thb-policy", "THB", SubAccountDto(code = "POL", balance = BigDecimal("500"))))
        )
        stubRates(emptyMap())
        val policy = TestHelpers.createTestAsset("THB-POLICY", "PRIVATE").copy(id = "thb-policy")
        whenever(assets.find("thb-policy")).thenReturn(policy)

        val netWorth = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(netWorth.standaloneCompositeValue).isNull()
        assertThat(netWorth.totalValue).isEqualByComparingTo("700")
        assertThat(netWorth.leftOut).containsExactly(LeftOut.of(policy, LeftOut.Reason.NO_RATE))
        assertThat(netWorth.holdingsValue).isEqualByComparingTo("700")
        assertThat(netWorth.healthcareReserve).isEqualByComparingTo("0")
        assertThat(netWorth.portfolios.single().value).isEqualByComparingTo("700")
        assertThat(netWorth.portfolios.single().percentage).isEqualByComparingTo("100")
    }

    @Test
    fun `should not know net worth beside an overdrawn account outside the portfolios that has no rate`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "700")
        val positions = positions(portfolio, "SGD", totalMarketValue = "700", *shares(portfolio to "700"))
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(
            listOf(config("thb-policy", "THB", SubAccountDto(code = "POL", balance = BigDecimal("-500"))))
        )
        stubRates(emptyMap())
        val policy = TestHelpers.createTestAsset("THB-POLICY", "PRIVATE").copy(id = "thb-policy")
        whenever(assets.find("thb-policy")).thenReturn(policy)

        val netWorth = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(listOf(netWorth.totalValue, netWorth.standaloneCompositeValue)).containsOnlyNulls()
        assertThat(netWorth.holdingsValue).isEqualByComparingTo("700")
        assertThat(netWorth.leftOut).containsExactly(LeftOut.of(policy, LeftOut.Reason.NO_RATE, debt = true))
        assertThat(netWorth.portfolios.single().percentage).isNull()
    }

    @Test
    fun `should add up what an account outside the portfolios is made of before telling whether it is a debt`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "700")
        stubAggregated(
            listOf(portfolio),
            positions(portfolio, "SGD", totalMarketValue = "700", *shares(portfolio to "700")),
            "SGD"
        )
        val parts = arrayOf("-500", "600").map { SubAccountDto(code = "P$it", balance = BigDecimal(it)) }
        whenever(assetConfigClient.findAll()).thenReturn(listOf(config("mixed", "THB", *parts.toTypedArray())))
        stubRates(emptyMap())
        whenever(assets.find("mixed")).thenReturn(TestHelpers.createTestAsset("MIXED", "PRIVATE"))

        val netWorth = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(netWorth.leftOut).singleElement().matches { !it.debt }
        assertThat(netWorth.totalValue).isEqualByComparingTo("700")
    }

    @Test
    fun `should not know net worth, nor the row, that an overdrawn account without a rate is left out of`() {
        val owing = portfolio("p1", "SGD", marketValue = "700", irr = "0.1", gainOnDay = "7")
        val other = portfolio("p2", "SGD", marketValue = "300", gainOnDay = "3")
        val positions =
            positions(owing, "SGD", totalMarketValue = "0", *shares(owing to "700", other to "300"))
        val overdrawn =
            position(TestHelpers.createTestAsset("EUR", "CASH"), owing, "SGD", marketValue = "0").apply {
                quantityValues = QuantityValues(sold = BigDecimal("-50"))
                moneyValues[Position.In.TRADE] = MoneyValues(Currency("EUR")).apply { marketValue = BigDecimal("-50") }
                getMoneyValues(Position.In.PORTFOLIO).marketValue = null
                portfolioBreakdown = listOf(PortfolioBreakdown("p1", "P1", "Portfolio p1", BigDecimal("-50")))
            }
        positions.add(overdrawn)
        positions.totals[Position.In.PORTFOLIO] =
            Totals(Currency("SGD"), marketValue = null, leftOut = listOf(LeftOut.of(overdrawn)))
        stubAggregated(listOf(owing, other), positions, "SGD")
        val account = config("cpf", "SGD", SubAccountDto(code = "OA", balance = BigDecimal("500")))
        whenever(assetConfigClient.findAll()).thenReturn(listOf(account))

        val result = netWorthService.calculate(listOf(owing, other), asAt, "SGD")

        assertThat(listOf(result.totalValue, result.holdingsValue, result.gainOnDayPercent, result.gainOnDayValue))
            .containsOnlyNulls()
        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("500")
        assertThat(result.leftOut).singleElement().matches { it.debt }
        assertThat(result.portfolios.map { it.percentage } + result.classificationBreakdown.map { it.percentage })
            .containsOnlyNulls()
        val (row, otherRow) = result.portfolios
        assertThat(listOf(row.value, row.irr, row.gainOnDayPercent, row.gainOnDayValue)).containsOnlyNulls()
        assertThat(otherRow.value).isEqualByComparingTo("300")
        assertThat(otherRow.gainOnDay).isEqualByComparingTo("3")
    }

    @Test
    fun `should sum gain on day over every position, as the published portfolio figure does`() {
        // Cash carries zero. A price whose changePercent reads zero still moved by
        // close - previousClose; that move counts, as it does in the totals.
        val portfolio = portfolio("p1", "SGD", marketValue = "3000")
        val priced =
            position(TestHelpers.createTestAsset("priced"), portfolio, "SGD", marketValue = "1000").apply {
                moneyValues[Position.In.PORTFOLIO]!!.gainOnDay = BigDecimal("25")
                moneyValues[Position.In.PORTFOLIO]!!.priceData =
                    PriceData().apply { changePercent = BigDecimal("0.025") }
            }
        val unmoved = position(TestHelpers.createTestAsset("unmoved"), portfolio, "SGD", marketValue = "1000")
        val noReportedChange =
            position(TestHelpers.createTestAsset("flat"), portfolio, "SGD", marketValue = "1000").apply {
                moneyValues[Position.In.PORTFOLIO]!!.gainOnDay = BigDecimal("7")
                moneyValues[Position.In.PORTFOLIO]!!.priceData = PriceData().apply { changePercent = BigDecimal.ZERO }
            }
        val positions = positions(portfolio, "SGD", totalMarketValue = "3000", priced, unmoved, noReportedChange)
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.gainOnDay).isEqualByComparingTo("32")
    }

    @Test
    fun `should report gain on day as a percentage of the previous day's net worth`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "2050")
        val priced =
            position(TestHelpers.createTestAsset("priced"), portfolio, "SGD", marketValue = "2050").apply {
                moneyValues[Position.In.PORTFOLIO]!!.gainOnDay = BigDecimal("50")
                moneyValues[Position.In.PORTFOLIO]!!.priceData =
                    PriceData().apply { changePercent = BigDecimal("0.025") }
            }
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "2050", priced), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.gainOnDayPercent).isEqualByComparingTo("2.50")
    }

    /**
     * A held position priced now at [closeNow] in its own currency (USD), worth [marketValue]
     * in SGD at today's [fxNow].
     */
    private fun held(
        code: String,
        portfolio: Portfolio,
        marketValue: String,
        closeNow: String,
        fxNow: String = "1"
    ): Position =
        position(TestHelpers.createTestAsset(code), portfolio, "SGD", marketValue).apply {
            moneyValues[Position.In.TRADE] =
                MoneyValues(usd).apply { priceData = PriceData().apply { close = BigDecimal(closeNow) } }
            moneyValues[Position.In.PORTFOLIO]!!.priceData =
                PriceData().apply { close = BigDecimal(closeNow).multiply(BigDecimal(fxNow)) }
        }

    private fun stubRateOn(
        date: String,
        rate: String
    ) {
        whenever(fxService.getRates(argThat<FxRequest> { rateDate == date }, eq(token))).thenReturn(
            FxResponse(
                FxPairResults(
                    rates = mapOf(IsoCurrencyPair("USD", "SGD") to FxRate(usd, Currency("SGD"), BigDecimal(rate)))
                )
            )
        )
    }

    private fun stubWeekAgoCloses(vararg closes: Pair<Position, String>) = stubClosesOn(WEEK_AGO, *closes)

    private fun stubClosesOn(
        on: String,
        vararg closes: Pair<Position, String>
    ) {
        whenever(tokenService.bearerToken).thenReturn(token)
        whenever(priceService.getPrices(argThat<PriceRequest> { date == on }, eq(token))).thenReturn(
            PriceResponse(
                closes.map { (position, close) ->
                    MarketData(position.asset, priceDate = LocalDate.parse(on), close = BigDecimal(close))
                }
            )
        )
    }

    @Test
    fun `should report the 7 day change of current holdings against their close a week before`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1100")
        val position = held("weekly", portfolio, marketValue = "1100", closeNow = "110")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1100", position), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubWeekAgoCloses(position to "100")

        stubRateOn(WEEK_AGO, "1")
        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        // Worth 1100 now at 110, so 1000 at last week's 100: up 100 on 1000.
        assertThat(result.weekChange).isEqualByComparingTo("100.00")
        assertThat(result.weekChangePercent).isEqualByComparingTo("10.00")
    }

    @Test
    fun `should report the 30 day change of current holdings against their close 30 days before`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1200")
        val position = held("monthly", portfolio, marketValue = "1200", closeNow = "120")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1200", position), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubClosesOn(MONTH_AGO, position to "100")
        stubRateOn(MONTH_AGO, "1")

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        // Worth 1200 now at 120, so 1000 at the close 30 days before: up 200 on 1000.
        assertThat(result.monthChange).isEqualByComparingTo("200.00")
        assertThat(result.monthChangePercent).isEqualByComparingTo("20.00")
    }

    @Test
    fun `should report the 1 year change of current holdings against their close 12 months before`() {
        val result = netWorthOfYearlyHolding(firstBought = "2020-05-01", closeOn = YEAR_AGO)

        // Worth 1500 now at 150, so 1000 at the close 12 months before: up 500 on 1000.
        assertThat(result.yearChange).isEqualByComparingTo("500.00")
        assertThat(result.yearChangePercent).isEqualByComparingTo("50.00")
        assertThat(result.yearChangeSinceInception).isFalse()
    }

    @Test
    fun `should report the change since inception when the first transaction is under a year old`() {
        val result = netWorthOfYearlyHolding(firstBought = "2023-09-04", closeOn = "2023-09-04")

        assertThat(result.yearChange).isEqualByComparingTo("500.00")
        assertThat(result.yearChangePercent).isEqualByComparingTo("50.00")
        assertThat(result.yearChangeSinceInception).isTrue()
    }

    @Test
    fun `should count a sold out holding's first transaction as the inception`() {
        val result =
            netWorthOfYearlyHolding(
                firstBought = "2023-09-04",
                soldOutFirstBought = "2023-06-01",
                closeOn = "2023-06-01"
            )

        assertThat(result.yearChange).isEqualByComparingTo("500.00")
        assertThat(result.yearChangeSinceInception).isTrue()
    }

    @Test
    fun `should report 1 year when the first transaction was exactly 12 months before`() {
        val result = netWorthOfYearlyHolding(firstBought = YEAR_AGO, closeOn = YEAR_AGO)

        assertThat(result.yearChange).isEqualByComparingTo("500.00")
        assertThat(result.yearChangeSinceInception).isFalse()
    }

    @Test
    fun `should report the 1 year change as unknown when no holding has a close then`() {
        val result = netWorthOfYearlyHolding(firstBought = "2020-05-01", closeOn = YEAR_AGO, close = null)

        assertThat(result.yearChange).isNull()
        assertThat(result.yearChangePercent).isNull()
        assertThat(result.yearChangeSinceInception).isFalse()
    }

    /**
     * Net worth of one holding worth 1500 now at 150, first bought on [firstBought], beside one
     * sold out and first bought on [soldOutFirstBought].
     */
    private fun netWorthOfYearlyHolding(
        firstBought: String,
        soldOutFirstBought: String = firstBought,
        closeOn: String,
        close: String? = "100"
    ): NetWorth {
        val portfolio = portfolio("p1", "SGD", marketValue = "1500")
        val holding = held("yearly", portfolio, marketValue = "1500", closeNow = "150")
        holding.dateValues.firstTransaction = LocalDate.parse(firstBought)
        val soldOut = position(TestHelpers.createTestAsset("sold"), portfolio, "SGD", marketValue = "0")
        soldOut.dateValues.firstTransaction = LocalDate.parse(soldOutFirstBought)
        stubAggregated(
            listOf(portfolio),
            positions(portfolio, "SGD", totalMarketValue = "1500", holding, soldOut),
            "SGD"
        )
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        if (close == null) {
            stubClosesOn(closeOn)
        } else {
            stubClosesOn(closeOn, holding to close)
            stubRateOn(closeOn, "1")
        }
        return netWorthService.calculate(listOf(portfolio), asAt, "SGD")
    }

    @Test
    fun `should read the week, month and year changes concurrently as the caller`() {
        val caller = TestingAuthenticationToken("caller", null)
        SecurityContextHolder.getContext().authentication = caller
        val portfolio = portfolio("p1", "SGD", marketValue = "1500")
        val holding = held("parallel", portfolio, marketValue = "1500", closeNow = "150")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1500", holding), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        whenever(tokenService.bearerToken).thenReturn(token)
        val probe = ConcurrencyProbe(3)
        whenever(priceService.getPrices(any(), eq(token))).thenAnswer { probe.arrive(PriceResponse()) }

        netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(probe.allMet).isTrue()
        assertThat(probe.callers).containsOnly(caller)
    }

    @Test
    fun `should leave a holding with no close a week before out of the 7 day change`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "2100")
        val priced = held("priced-week", portfolio, marketValue = "1100", closeNow = "110")
        val newer = held("listed-this-week", portfolio, marketValue = "1000", closeNow = "50")
        stubAggregated(
            listOf(portfolio),
            positions(portfolio, "SGD", totalMarketValue = "2100", priced, newer),
            "SGD"
        )
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubWeekAgoCloses(priced to "100")

        stubRateOn(WEEK_AGO, "1")
        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.weekChange).isEqualByComparingTo("100.00")
        assertThat(result.weekChangePercent).isEqualByComparingTo("5.00")
    }

    @Test
    fun `should need no rate of a week before for what is worth nothing now or had no close then`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1150")
        val pounds = MoneyValues(Currency("GBP")).apply { priceData = PriceData().apply { close = BigDecimal("50") } }
        val abroad = { code: String, value: String ->
            held(code, portfolio, value, closeNow = "50").apply { moneyValues[Position.In.TRADE] = pounds }
        }
        val priced = held("still-held", portfolio, marketValue = "1100", closeNow = "110")
        val sold = abroad("sold-out", "0")
        val newer = abroad("listed-since", "50")
        stubAggregated(
            listOf(portfolio),
            positions(portfolio, "SGD", totalMarketValue = "1150", priced, sold, newer),
            "SGD"
        )
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubWeekAgoCloses(priced to "100", sold to "40")
        stubRateOn(WEEK_AGO, "1")

        assertThat(netWorthService.calculate(listOf(portfolio), asAt, "SGD").weekChange).isEqualByComparingTo("100.00")
    }

    @Test
    fun `should report the 7 day change as unknown when the week ago prices cannot be read`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1100")
        val position = held("week-outage", portfolio, marketValue = "1100", closeNow = "110")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1100", position), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        whenever(tokenService.bearerToken).thenReturn(token)
        whenever(priceService.getPrices(any(), eq(token))).thenThrow(BusinessException("svc-data unavailable"))

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.holdingsValue).isEqualByComparingTo("1100")
        assertThat(result.weekChange).isNull()
        assertThat(result.weekChangePercent).isNull()
    }

    @Test
    fun `should report the 7 day change as unknown when no holding has a week ago close`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1100")
        val position = held("week-unpriced", portfolio, marketValue = "1100", closeNow = "110")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1100", position), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubWeekAgoCloses()

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.weekChangePercent).isNull()
        verify(fxService, never()).getRates(any(), any())
    }

    @Test
    fun `should not ask for week ago prices when nothing held is priced`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1000")
        val unpriced = position(TestHelpers.createTestAsset("unpriced-week"), portfolio, "SGD", marketValue = "1000")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1000", unpriced), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.weekChange).isNull()
        assertThat(result.weekChangePercent).isNull()
        verify(priceService, never()).getPrices(any(), any())
    }

    @Test
    fun `should include the week's FX move in the 7 day change of a foreign holding`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1100")
        // 8 units at 110 USD, 1.25 SGD to the USD today: 1100 SGD.
        val position = held("fx-week", portfolio, marketValue = "1100", closeNow = "110", fxNow = "1.25")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1100", position), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubWeekAgoCloses(position to "100")
        stubRateOn(WEEK_AGO, "1.20")

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        // A week ago: 8 x 100 USD x 1.20 = 960 SGD. Up 140, not the 100 the price alone gives.
        assertThat(result.weekChange).isEqualByComparingTo("140.00")
    }

    @Test
    fun `should report the 7 day change as unknown when the week ago FX rate cannot be read`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1100")
        val position = held("fx-outage", portfolio, marketValue = "1100", closeNow = "110", fxNow = "1.25")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1100", position), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubWeekAgoCloses(position to "100")
        whenever(fxService.getRates(any<FxRequest>(), eq(token))).thenThrow(BusinessException("svc-data unavailable"))

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.holdingsValue).isEqualByComparingTo("1100")
        assertThat(result.weekChange).isNull()
    }

    @Test
    fun `should leave the 7 day change unknown, not fail the headline, when asAt cannot be parsed`() {
        val badAsAt = "not-a-date"
        val portfolio = portfolio("p1", "SGD", marketValue = "1100")
        val position = held("bad-date", portfolio, marketValue = "1100", closeNow = "110")
        stubAggregated(
            listOf(portfolio),
            positions(portfolio, "SGD", totalMarketValue = "1100", position),
            "SGD",
            badAsAt
        )
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), badAsAt, "SGD")

        assertThat(result.holdingsValue).isEqualByComparingTo("1100")
        assertThat(result.weekChange).isNull()
    }

    @Test
    fun `should group classification breakdown into liquidity groups with percentages`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "4000")
        val equity =
            position(
                TestHelpers.createTestAsset("eq").apply { reportCategory = AssetCategory.REPORT_EQUITY },
                portfolio,
                "SGD",
                marketValue = "1000"
            )
        val etf =
            position(
                TestHelpers.createTestAsset("etf").apply { reportCategory = AssetCategory.REPORT_ETF },
                portfolio,
                "SGD",
                marketValue = "1000"
            )
        val cash =
            position(
                TestHelpers.createTestAsset("cash").apply { reportCategory = AssetCategory.REPORT_CASH },
                portfolio,
                "SGD",
                marketValue = "1000"
            )
        val property =
            position(
                TestHelpers.createTestAsset("home").apply { reportCategory = AssetCategory.REPORT_PROPERTY },
                portfolio,
                "SGD",
                marketValue = "500"
            )
        val pension =
            position(
                TestHelpers.createTestAsset("cpf").apply { reportCategory = AssetCategory.REPORT_RETIREMENT_FUND },
                portfolio,
                "SGD",
                marketValue = "250"
            )
        val other =
            position(
                TestHelpers.createTestAsset("misc").apply { reportCategory = "Collectible" },
                portfolio,
                "SGD",
                marketValue = "250"
            )
        val positions =
            positions(portfolio, "SGD", totalMarketValue = "4000", equity, etf, cash, property, pension, other)
        stubAggregated(listOf(portfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.classificationBreakdown.map { it.classification })
            .containsExactly("Investment", "Cash", "Property", "Retirement", "Other")
        val byGroup = result.classificationBreakdown.associateBy { it.classification }
        assertThat(byGroup["Investment"]!!.value).isEqualByComparingTo("2000")
        assertThat(byGroup["Investment"]!!.percentage).isEqualByComparingTo("50.00")
        assertThat(byGroup["Cash"]!!.percentage).isEqualByComparingTo("25.00")
        assertThat(byGroup["Property"]!!.percentage).isEqualByComparingTo("12.50")
        assertThat(byGroup["Retirement"]!!.percentage).isEqualByComparingTo("6.25")
        assertThat(byGroup["Other"]!!.percentage).isEqualByComparingTo("6.25")
    }

    @Test
    fun `should value each portfolio's row by its part of the holdings and compute percentage of total`() {
        val sgdPortfolio = portfolio("p-sgd", "SGD", marketValue = "37000", irr = "0.05")
        // Its value was stored in dollars: converted again, it is not the 51,199.10 the holdings come to.
        val usdPortfolio = portfolio("p-usd", "USD", marketValue = "40000", irr = "0.10")
        val portfolios = arrayOf(sgdPortfolio to "37000", usdPortfolio to "51199.10")
        val positions = positions(sgdPortfolio, "SGD", totalMarketValue = "88199.10", *shares(*portfolios))
        stubAggregated(listOf(sgdPortfolio, usdPortfolio), positions, "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val result = netWorthService.calculate(listOf(sgdPortfolio, usdPortfolio), asAt, "SGD")

        assertThat(result.portfolioCount).isEqualTo(2)
        assertThat(result.totalValue).isEqualByComparingTo("88199.10")
        val rows = result.portfolios.associateBy { it.id }
        assertThat(rows["p-sgd"]!!.code).isEqualTo("P-SGD")
        assertThat(rows["p-sgd"]!!.name).isEqualTo("Portfolio p-sgd")
        assertThat(rows["p-sgd"]!!.value).isEqualByComparingTo("37000.00")
        assertThat(rows["p-sgd"]!!.percentage).isEqualByComparingTo("41.95")
        assertThat(rows["p-sgd"]!!.irr).isEqualByComparingTo("0.05")
        assertThat(rows["p-usd"]!!.value).isEqualByComparingTo("51199.10")
        assertThat(rows["p-usd"]!!.percentage).isEqualByComparingTo("58.05")
        assertThat(rows["p-usd"]!!.irr).isEqualByComparingTo("0.10")
        val captor = argumentCaptor<FxRequest>()
        verify(fxService).getRates(captor.capture(), eq(token))
        assertThat(captor.firstValue.pairs).containsExactly(IsoCurrencyPair("USD", "SGD"))
    }

    @Test
    fun `should convert each portfolio's gain on day from base currency`() {
        val sgdPortfolio = portfolio("p-sgd", "SGD", marketValue = "37000", gainOnDay = "-150")
        val usdPortfolio = portfolio("p-usd", "USD", marketValue = "40000", gainOnDay = "250")
        val unvalued = portfolio("p-new", "SGD", marketValue = "0")
        val portfolios = listOf(sgdPortfolio, usdPortfolio, unvalued)
        val shares = shares(sgdPortfolio to "37000", usdPortfolio to "51200")
        stubAggregated(portfolios, positions(sgdPortfolio, "SGD", totalMarketValue = "88200", *shares), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val rows = netWorthService.calculate(portfolios, asAt, "SGD").portfolios.associateBy { it.id }

        assertThat(rows["p-sgd"]!!.gainOnDay).isEqualByComparingTo("-150.00")
        assertThat(rows["p-usd"]!!.gainOnDay).isEqualByComparingTo("320.00")
        assertThat(rows["p-new"]!!.gainOnDay).isEqualByComparingTo("0")
    }

    @Test
    fun `should report each portfolio's gain on day as a percentage of its previous value`() {
        val sgdPortfolio = portfolio("p-sgd", "SGD", marketValue = "37000", gainOnDay = "-150")
        val usdPortfolio = portfolio("p-usd", "USD", marketValue = "40000", gainOnDay = "250")
        val unvalued = portfolio("p-new", "SGD", marketValue = "0")
        val portfolios = listOf(sgdPortfolio, usdPortfolio, unvalued)
        val shares = shares(sgdPortfolio to "37000", usdPortfolio to "51200")
        stubAggregated(portfolios, positions(sgdPortfolio, "SGD", totalMarketValue = "88200", *shares), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val rows = netWorthService.calculate(portfolios, asAt, "SGD").portfolios.associateBy { it.id }

        // -150 / (37000 + 150) and 320 / (51200 - 320), in percentage points.
        assertThat(rows["p-sgd"]!!.gainOnDayPercent).isEqualByComparingTo("-0.40")
        assertThat(rows["p-usd"]!!.gainOnDayPercent).isEqualByComparingTo("0.63")
        assertThat(rows["p-new"]!!.gainOnDayPercent).isNull()
    }

    @Test
    fun `should divide a portfolio's stored change by the value stored with it`() {
        val portfolio =
            portfolio("p-usd", "USD", marketValue = "40000", gainOnDay = "250")
                .copy(gainOnDayValue = BigDecimal("10250"))
        val shares = shares(portfolio to "51200")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "51200", *shares), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val row = netWorthService.calculate(listOf(portfolio), asAt, "SGD").portfolios.single()

        assertThat(row.gainOnDayValue).isEqualByComparingTo("13120")
        assertThat(row.gainOnDayPercent).isEqualByComparingTo("2.5")
    }

    @Test
    fun `should not name a holding at the return when only its price was old`() {
        val old = LeftOut.of(TestHelpers.createTestAsset("only-p-usd"), LeftOut.Reason.NO_CHANGE)
        val portfolio = portfolio("p-usd", "USD", marketValue = "40000", gainOnDay = "0").copy(leftOut = listOf(old))
        val shares = shares(portfolio to "40000")
        stubAggregated(listOf(portfolio), positions(portfolio, "USD", totalMarketValue = "40000", *shares), "USD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val row = netWorthService.calculate(listOf(portfolio), asAt, "USD").portfolios.single()

        assertThat(row.leftOut).containsExactly(old)
    }

    @Test
    fun `should not know a portfolio's change when it was valued without one`() {
        val portfolio =
            portfolio("p-usd", "USD", marketValue = "40000").copy(
                valuedAt = LocalDate.of(2026, 3, 6),
                leftOut = listOf(LeftOut.of(TestHelpers.createTestAsset("only-p-usd"), LeftOut.Reason.NO_CHANGE))
            )
        val shares = shares(portfolio to "40000")
        stubAggregated(listOf(portfolio), positions(portfolio, "USD", totalMarketValue = "40000", *shares), "USD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val row = netWorthService.calculate(listOf(portfolio), asAt, "USD").portfolios.single()

        assertThat(row.value).isEqualByComparingTo("40000")
        assertThat(listOf(row.gainOnDay, row.gainOnDayPercent)).containsOnlyNulls()
    }

    @Test
    fun `should show the stored change without a holding that is left out of it, and name it`() {
        val named = LeftOut.of(TestHelpers.createTestAsset("only-p-usd"), LeftOut.Reason.NO_PRICE)
        val portfolio =
            portfolio("p-usd", "USD", marketValue = "40000", gainOnDay = "250")
                .copy(gainOnDayValue = BigDecimal("10250"), leftOut = listOf(named))
        val shares = shares(portfolio to "51200")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "51200", *shares), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())
        stubRates(mapOf(IsoCurrencyPair("USD", "SGD") to "1.28"))

        val row = netWorthService.calculate(listOf(portfolio), asAt, "SGD").portfolios.single()

        // It has a price again, and is in the value; the change was stored without it.
        assertThat(row.value).isEqualByComparingTo("51200")
        assertThat(row.gainOnDay).isEqualByComparingTo("320")
        assertThat(row.leftOut).containsExactly(
            named.copy(
                reason = LeftOut.Reason.NO_COST,
                figures = setOf(LeftOut.Figure.GAIN, LeftOut.Figure.CHANGE)
            )
        )
    }

    @Test
    fun `should group index assets as investment`() {
        val portfolio = portfolio("p1", "SGD", marketValue = "1000")
        val index =
            position(
                TestHelpers.createTestAsset("idx").apply { reportCategory = AssetCategory.REPORT_INDEX },
                portfolio,
                "SGD",
                marketValue = "1000"
            )
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "1000", index), "SGD")
        whenever(assetConfigClient.findAll()).thenReturn(emptyList())

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.classificationBreakdown.map { it.classification }).containsExactly("Investment")
        assertThat(result.classificationBreakdown.first().value).isEqualByComparingTo("1000")
    }

    @Test
    fun `should keep total value equal to the sum of its rounded components`() {
        // money(0.005) + money(0.005) = 0.02, but money(0.005 + 0.005) = 0.01.
        val portfolio = portfolio("p1", "SGD", marketValue = "0.01")
        val share = shares(portfolio to "0.005")
        stubAggregated(listOf(portfolio), positions(portfolio, "SGD", totalMarketValue = "0.005", *share), "SGD")
        whenever(assetConfigClient.findAll())
            .thenReturn(listOf(config("cpf", "SGD", SubAccountDto(code = "OA", balance = BigDecimal("0.005")))))

        val result = netWorthService.calculate(listOf(portfolio), asAt, "SGD")

        assertThat(result.holdingsValue).isEqualByComparingTo("0.01")
        assertThat(result.standaloneCompositeValue).isEqualByComparingTo("0.01")
        assertThat(result.totalValue).isEqualByComparingTo(result.holdingsValue!!.add(result.standaloneCompositeValue))
        assertThat(result.portfolios.single().percentage).isEqualByComparingTo("50.00")
    }

    private fun portfolio(
        id: String,
        currencyCode: String,
        marketValue: String,
        irr: String = "0",
        gainOnDay: String? = null
    ): Portfolio =
        Portfolio(
            id = id,
            code = id.uppercase(),
            name = "Portfolio $id",
            marketValue = BigDecimal(marketValue),
            irr = BigDecimal(irr),
            gainOnDay = gainOnDay?.let(::BigDecimal),
            currency = Currency(currencyCode),
            base = Currency(currencyCode),
            owner = Constants.owner
        )

    private fun position(
        asset: com.beancounter.common.model.Asset,
        portfolio: Portfolio,
        currencyCode: String,
        marketValue: String
    ): Position =
        Position(asset = asset, portfolio = portfolio).apply {
            moneyValues[Position.In.PORTFOLIO] =
                MoneyValues(Currency(currencyCode)).apply { this.marketValue = BigDecimal(marketValue) }
        }

    /** One holding for each portfolio, all of it that portfolio's. */
    private fun shares(vararg values: Pair<Portfolio, String>): Array<Position> =
        values
            .map { (portfolio, value) ->
                position(TestHelpers.createTestAsset("only-${portfolio.id}"), portfolio, "SGD", value).apply {
                    quantityValues = QuantityValues(purchased = BigDecimal.TEN)
                    portfolioBreakdown =
                        listOf(PortfolioBreakdown(portfolio.id, portfolio.code, portfolio.name, BigDecimal.TEN))
                }
            }.toTypedArray()

    private fun positions(
        portfolio: Portfolio,
        currencyCode: String,
        totalMarketValue: String,
        vararg items: Position
    ): Positions {
        val positions = Positions(portfolio)
        items.forEach { positions.add(it) }
        positions.totals[Position.In.PORTFOLIO] =
            Totals(currency = Currency(currencyCode), marketValue = BigDecimal(totalMarketValue))
        return positions
    }

    private fun config(
        assetId: String,
        rentalCurrency: String,
        vararg subAccounts: SubAccountDto
    ): PrivateAssetConfigDto =
        PrivateAssetConfigDto(
            assetId = assetId,
            rentalCurrency = rentalCurrency,
            subAccounts = subAccounts.toList()
        )

    private fun stubAggregated(
        portfolios: List<Portfolio>,
        positions: Positions,
        currency: String,
        valuationDate: String = asAt
    ) {
        whenever(
            valuationService.getAggregatedPositions(
                eq(AggregateValuationRequest(portfolios, valuationDate, true, currency, false))
            )
        ).thenReturn(PositionResponse(positions))
    }

    private fun stubRates(rates: Map<IsoCurrencyPair, String>) {
        whenever(tokenService.bearerToken).thenReturn(token)
        whenever(fxService.getRates(any<FxRequest>(), eq(token))).thenReturn(
            FxResponse(
                FxPairResults(
                    rates =
                        rates.mapValues { (pair, rate) ->
                            FxRate(from = Currency(pair.from), to = Currency(pair.to), rate = BigDecimal(rate))
                        }
                )
            )
        )
    }

    private companion object {
        const val WEEK_AGO = "2024-01-08"
        const val MONTH_AGO = "2023-12-16"
        const val YEAR_AGO = "2023-01-15"
    }
}