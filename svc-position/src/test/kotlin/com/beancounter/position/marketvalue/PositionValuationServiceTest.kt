package com.beancounter.position.marketvalue

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.ClassificationClient
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.AssetClassificationSummary
import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.QuantityValues
import com.beancounter.common.utils.BcJson
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.US
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.PositionIrr
import com.beancounter.position.utils.ConcurrencyProbe
import com.beancounter.position.utils.TestHelpers
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Test suite for PositionValuationService to ensure proper position valuation functionality.
 *
 * This class tests:
 * - Position value computation when assets are provided
 * - Handling of empty asset lists
 * - Integration with price and FX services
 * - Market data processing and valuation calculations
 *
 * Tests verify that the PositionValuationService correctly computes
 * financial position values based on market data and exchange rates.
 */

@ExtendWith(MockitoExtension::class)
class PositionValuationServiceTest {
    @Mock
    private lateinit var fxUtils: FxUtils

    @Mock
    private lateinit var priceService: PriceService

    @Mock
    private lateinit var fxRateService: FxService

    @Mock
    private lateinit var tokenService: TokenService

    @Mock
    private lateinit var irrCalculator: IrrCalculator

    @Mock
    private lateinit var classificationClient: ClassificationClient

    @Mock
    private lateinit var calculationSupport: PositionCalculationSupport

    private lateinit var valuationService: PositionValuationService

    private lateinit var valuationDataSource: ValuationDataSource

    val portfolio: Portfolio = TestHelpers.createTestPortfolio("PositionValuationServiceTest")

    @BeforeEach
    fun setup() {
        Mockito
            .lenient()
            .`when`(classificationClient.getClassifications(any()))
            .thenReturn(BulkClassificationResponse())
        valuationDataSource =
            ValuationDataSource(priceService, fxRateService, fxUtils, classificationClient, tokenService)
        valuationService = service(calculationSupport)
    }

    private fun service(support: PositionCalculationSupport): PositionValuationService {
        val gains = Gains()
        return PositionValuationService(
            marketValue = MarketValue(gains, DateUtils()),
            gains = gains,
            dateUtils = DateUtils(),
            positionIrr = PositionIrr(irrCalculator),
            valuationDataSource = valuationDataSource,
            calculationSupport = support
        )
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `should fetch prices, rates and classifications concurrently as the caller`() {
        val caller = TestingAuthenticationToken("caller", null)
        SecurityContextHolder.getContext().authentication = caller
        val asset = TestHelpers.createTestAsset("Asset1", US.code)
        val positions =
            TestHelpers.createTestPositions(
                portfolio,
                listOf(TestHelpers.createTestPosition(asset, portfolio))
            )
        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        val probe = ConcurrencyProbe(3)
        whenever(priceService.getPrices(any(), any())).thenAnswer { probe.arrive(PriceResponse()) }
        whenever(fxRateService.getRates(any(), any())).thenAnswer { probe.arrive(FxResponse()) }
        whenever(classificationClient.getClassifications(any())).thenAnswer {
            probe.arrive(BulkClassificationResponse())
        }

        runBlocking { valuationDataSource.read(positions, "Token Value") }

        assertThat(probe.allMet).isTrue()
        assertThat(probe.callers).containsOnly(caller)
    }

    @Test
    fun `should set Cash sector on cash assets`() {
        val cashAsset = TestHelpers.createTestAsset("USD", "OFFM")
        cashAsset.assetCategory = AssetCategory(id = AssetCategory.REPORT_CASH, name = "Cash")
        val position = TestHelpers.createTestPosition(cashAsset, portfolio)

        val result = valueWithoutPrices(position)

        assertThat(
            result.positions.values
                .first()
                .asset.sector
        ).isEqualTo(AssetCategory.REPORT_CASH)
    }

    @Test
    fun `should apply sector and industry from the classification service`() {
        val equityAsset = TestHelpers.createTestAsset("AAPL", US.code)
        equityAsset.assetCategory = AssetCategory(id = AssetCategory.REPORT_EQUITY, name = "Equity")
        whenever(classificationClient.getClassifications(any())).thenReturn(
            BulkClassificationResponse(
                mapOf(
                    equityAsset.id to
                        AssetClassificationSummary(
                            assetId = equityAsset.id,
                            sector = "Information Technology",
                            industry = "Consumer Electronics"
                        )
                )
            )
        )

        val result = valueWithoutPrices(TestHelpers.createTestPosition(equityAsset, portfolio))

        val equity =
            result.positions.values
                .first()
                .asset
        assertThat(equity.sector).isEqualTo("Information Technology")
        assertThat(equity.industry).isEqualTo("Consumer Electronics")
    }

    @Test
    fun `should search for the return of each group only when a reader asks for them`() {
        val held = TestHelpers.createTestPosition(TestHelpers.createTestAsset("AAPL", US.code), portfolio)

        val result = valueWithoutPrices(held)

        // The holding's own return, held once, and the total's: one currency each.
        verify(irrCalculator, times(2)).calculate(any())
        val returns = result.groupReturns
        assertThat(returns.keys).containsExactlyInAnyOrder(*GroupByPreference.entries.toTypedArray())
        assertThat(BcJson.objectMapper.readTree(BcJson.objectMapper.writeValueAsString(result)).has("groupReturns"))
            .isTrue()
        verify(irrCalculator, times(2 + GroupByPreference.entries.size)).calculate(any())
    }

    @Test
    fun `should search again for the lifetime return of a holding that was closed and reopened`() {
        val reopened = TestHelpers.createTestPosition(TestHelpers.createTestAsset("AAPL", US.code), portfolio)
        reopened.cashFlowsIn(Position.In.TRADE).closedCycles.add(CashFlow(-1.0, LocalDate.of(2020, 1, 2)))

        valueWithoutPrices(reopened)

        verify(irrCalculator, times(3)).calculate(any())
    }

    @Test
    fun `should name the held assets no price was found for`() {
        val held = TestHelpers.createTestPosition(TestHelpers.createTestAsset("AAPL", US.code), portfolio)
        val sold = TestHelpers.createTestPosition(TestHelpers.createTestAsset("SOLD", US.code), portfolio)
        held.quantityValues = QuantityValues(purchased = BigDecimal.TEN)

        assertThat(valueWithoutPrices(held).unpriced).containsExactly(held.asset)
        assertThat(valueWithoutPrices(sold).unpriced).isEmpty()
    }

    private fun valueWithoutPrices(position: Position): Positions {
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(PriceResponse(emptyList()))
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())
        val moneyValues = MoneyValues(portfolio.currency)
        Mockito.lenient().`when`(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(moneyValues)
        Mockito.lenient().`when`(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(moneyValues)
        Mockito
            .lenient()
            .`when`(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(moneyValues)
        Mockito.lenient().`when`(calculationSupport.calculateRoi(any())).thenReturn(BigDecimal.ZERO)
        Mockito.lenient().`when`(irrCalculator.calculate(any())).thenReturn(0.0)
        val asset = position.asset
        return valuationService.value(
            TestHelpers.createTestPositions(portfolio, listOf(position)),
            setOf(TestHelpers.createTestAssetInput(asset.market.code, asset.code))
        )
    }

    @Test
    fun `should correctly compute values when assets are not empty`() {
        // Given
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("Asset1", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val positions =
            TestHelpers.createTestPositions(
                portfolio,
                listOf(TestHelpers.createTestPosition(asset, portfolio))
            )

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        // Mock calculation support methods to return proper MoneyValues
        val mockMoneyValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(
            calculationSupport.calculatePortfolioMoneyValues(any(), any())
        ).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(BigDecimal.ZERO)
        whenever(irrCalculator.calculate(any())).thenReturn(0.0)

        // When
        val result = valuationService.value(positions, assetInputs)

        // Then
        assertThat(result).isNotNull()
        verify(priceService).getPrices(any(), any())
    }

    @Test
    fun `should total the change on day in the base and portfolio views`() {
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("DayMover", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal("100"))
        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))
        val marketData = TestHelpers.createTestMarketData(asset, BigDecimal("10.00"))
        marketData.previousClose = BigDecimal("9.00")
        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(PriceResponse(listOf(marketData)))
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())
        whenever(irrCalculator.calculate(any())).thenReturn(0.0)

        val result =
            service(PositionCalculationSupport()).value(positions, assetInputs)

        listOf(Position.In.BASE, Position.In.PORTFOLIO).forEach { view ->
            val totals = result.totals.getValue(view)
            assertThat(totals.gainOnDay).isEqualByComparingTo("100")
            assertThat(totals.getGainOnDayPercent()).isEqualByComparingTo("11.11")
        }
        assertThat(result.totals.getValue(Position.In.TRADE).gainOnDay).isEqualByComparingTo("0")
    }

    @Test
    fun `should ask for live prices when valuing live`() {
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("LiveAsset", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val positions =
            TestHelpers.createTestPositions(
                portfolio,
                listOf(TestHelpers.createTestPosition(asset, portfolio))
            )
        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getLivePrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())
        val moneyValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(moneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(moneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any())).thenReturn(moneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(BigDecimal.ZERO)
        whenever(irrCalculator.calculate(any())).thenReturn(0.0)

        valuationService.value(positions, assetInputs, live = true)

        verify(priceService).getLivePrices(any(), any())
    }

    @Test
    fun `should return positions unchanged when assets are empty`() {
        // Given
        val positions = TestHelpers.createTestPositions(portfolio, emptyList())

        // When
        val result = valuationService.value(positions, emptyList())

        // Then
        assertThat(result).isEqualTo(positions)
    }

    @Test
    fun `should report the return of the holding's cash flows beside its ROI, however short the holding`() {
        // Given - position opened 100 days ago (less than 365 day threshold)
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("SHORT_HOLD", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)
        position.dateValues.opened = LocalDate.now().minusDays(100)
        // Ensure position has quantity (not sold-out)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val expectedRoi = BigDecimal("0.38")
        val mockMoneyValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(expectedRoi)
        // The calculator alone decides whether to annualise; the valuation reports what it says
        whenever(irrCalculator.calculate(any())).thenReturn(0.27)

        // When
        valuationService.value(positions, assetInputs)

        // Then - lifetime ROI is reported as ROI; the IRR is the holding's own return
        // (called 3 times for trade/base/portfolio)
        verify(calculationSupport, org.mockito.kotlin.times(3))
            .updateTotals(
                any(),
                any(),
                org.mockito.kotlin.eq(expectedRoi),
                org.mockito.kotlin.eq(BigDecimal.valueOf(0.27))
            )
    }

    @Test
    fun `should report the lifetime IRR of a re-bought position across its closed cycles`() {
        // Given - a holding re-bought 30 days ago after an earlier round trip
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("REBOUGHT", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)
        position.dateValues.opened = LocalDate.now().minusDays(30)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        position.periodicCashFlows.closedCycles.add(CashFlow(-1000.0, LocalDate.now().minusYears(2)))
        position.periodicCashFlows.closedCycles.add(CashFlow(1500.0, LocalDate.now().minusYears(1)))
        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val tradeValues = MoneyValues(portfolio.currency)
        val baseValues = MoneyValues(portfolio.currency)
        val portfolioValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(tradeValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(baseValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any())).thenReturn(portfolioValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(BigDecimal("0.16"))
        whenever(irrCalculator.calculate(any())).thenReturn(0.25)

        // When
        valuationService.value(positions, assetInputs)

        // Then - every view carries the lifetime IRR over the closed cycles and the current one
        val lifetimeFlows = argumentCaptor<PeriodicCashFlows>()
        verify(irrCalculator, org.mockito.kotlin.atLeastOnce()).calculate(lifetimeFlows.capture())
        assertThat(lifetimeFlows.allValues.map { it.cashFlows.size }).contains(3)
        assertThat(listOf(tradeValues, baseValues, portfolioValues).map { it.lifetimeIrr })
            .allSatisfy { assertThat(it).isEqualByComparingTo("0.25") }
    }

    @Test
    fun `BALANCE-established position anchors IRR opening investment to cost basis`() {
        // Mary's CPF (Retirement Fund, non-cash): opening BALANCE 88,000 sets
        // cost basis but is NOT a cash flow, while the terminal market value
        // includes it -> the principal looked like pure return (3805% IRR).
        // The valuation must prepend the cost-basis shortfall as an opening
        // investment cash flow. Cost basis 90,312.5, recorded ADD -2,312.5 ->
        // expected anchor -88,000.
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("CPF_LIKE", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)
        position.dateValues.opened = LocalDate.now().minusDays(400)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        // Only the small contribution was recorded as a cash flow; the 88,000
        // opening balance is missing (BALANCE is excluded from cash flows).
        position.periodicCashFlows.add(
            com.beancounter.common.model.Trn(
                trnType = com.beancounter.common.model.TrnType.ADD,
                asset = asset,
                tradeDate = LocalDate.now().minusDays(400),
                tradeAmount = BigDecimal("2312.5"),
                portfolio = portfolio
            )
        )
        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val mockMoneyValues = MoneyValues(portfolio.currency)
        mockMoneyValues.costValue = BigDecimal("90312.5")
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(BigDecimal("0.38"))
        whenever(irrCalculator.calculate(any())).thenReturn(0.0)

        valuationService.value(positions, assetInputs)

        val captor = org.mockito.kotlin.argumentCaptor<com.beancounter.common.model.PeriodicCashFlows>()
        verify(irrCalculator, org.mockito.kotlin.atLeastOnce()).calculate(captor.capture())
        val anchored =
            captor.allValues.any { pcf ->
                pcf.cashFlows.any { kotlin.math.abs(it.amount - (-88000.0)) < 0.01 }
            }
        assertThat(anchored)
            .`as`("opening cost-basis shortfall (-88000) prepended as investment cash flow")
            .isTrue()
    }

    @Test
    fun `should use IRR calculator for positions held longer than minHoldingDays`() {
        // Given - position opened 400 days ago (more than 365 day threshold)
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("LONG_HOLD", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)
        position.dateValues.opened = LocalDate.now().minusDays(400)

        // Add historical cash flow so IRR can be calculated
        position.periodicCashFlows.cashFlows.add(
            com.beancounter.common.model
                .CashFlow(-1000.0, LocalDate.now().minusDays(400))
        )
        // Ensure position has quantity so terminal cash flow gets added
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)

        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val expectedRoi = BigDecimal("0.38")
        val mockMoneyValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(expectedRoi)
        whenever(irrCalculator.calculate(any())).thenReturn(0.27)

        // When
        valuationService.value(positions, assetInputs)

        // Then - verify updateTotals was called with different ROI and IRR values
        // For long holding periods, the IRR should be calculated (different from ROI)
        // Called 3 times for trade/base/portfolio
        verify(calculationSupport, org.mockito.kotlin.times(3))
            .updateTotals(any(), any(), org.mockito.kotlin.eq(expectedRoi), org.mockito.kotlin.eq(BigDecimal("0.27")))
    }

    @Test
    fun `should use IRR for sold-out position held longer than minHoldingDays`() {
        // Given - sold-out position with opened date 500 days ago (preserved after sell-out)
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("SOLD_OUT", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)

        // Simulate sold-out position: quantity = 0, but opened date preserved for display
        position.quantityValues = QuantityValues(purchased = BigDecimal.ZERO, sold = BigDecimal.ZERO)
        position.dateValues.opened = LocalDate.now().minusDays(500) // Preserved after sell-out
        position.dateValues.firstTransaction = LocalDate.now().minusDays(500) // Historical date

        // Add some cash flows to simulate historical trading
        position.periodicCashFlows.cashFlows.add(
            com.beancounter.common.model
                .CashFlow(-1000.0, LocalDate.now().minusDays(500))
        )
        position.periodicCashFlows.cashFlows.add(
            com.beancounter.common.model
                .CashFlow(1200.0, LocalDate.now().minusDays(100))
        )

        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val expectedRoi = BigDecimal("0.20") // 20% ROI
        val mockMoneyValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(expectedRoi)
        whenever(irrCalculator.calculate(any())).thenReturn(0.18) // XIRR returns different value

        // When
        valuationService.value(positions, assetInputs)

        // Then - verify updateTotals was called with XIRR (not ROI) since held > 365 days
        // Should use opened date (500 days ago) to determine holding period
        verify(calculationSupport, org.mockito.kotlin.times(3))
            .updateTotals(any(), any(), org.mockito.kotlin.eq(expectedRoi), org.mockito.kotlin.eq(BigDecimal("0.18")))
    }

    @Test
    fun `should report the IRR of a sold-out position held less than minHoldingDays, not its ROI`() {
        // Given - sold-out position with opened date 200 days ago (less than threshold)
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("SOLD_OUT_SHORT", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)

        // Simulate sold-out position: quantity = 0, opened preserved after sell-out
        position.quantityValues = QuantityValues(purchased = BigDecimal.ZERO, sold = BigDecimal.ZERO)
        position.dateValues.opened = LocalDate.now().minusDays(200) // Preserved, less than 365 days
        position.dateValues.firstTransaction = LocalDate.now().minusDays(200)

        position.periodicCashFlows.cashFlows.add(CashFlow(-1000.0, LocalDate.now().minusDays(200)))
        position.periodicCashFlows.cashFlows.add(CashFlow(1120.0, LocalDate.now().minusDays(100)))

        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        whenever(priceService.getPrices(any(), any())).thenReturn(
            PriceResponse(listOf(TestHelpers.createTestMarketData(asset)))
        )
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val expectedRoi = BigDecimal("0.15")
        val mockMoneyValues = MoneyValues(portfolio.currency)
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(expectedRoi)
        whenever(irrCalculator.calculate(any())).thenReturn(0.12)

        // When
        valuationService.value(positions, assetInputs)

        // Then - ROI and IRR stay apart: the IRR of a short holding is its money-weighted return
        verify(calculationSupport, org.mockito.kotlin.times(3))
            .updateTotals(any(), any(), org.mockito.kotlin.eq(expectedRoi), org.mockito.kotlin.eq(BigDecimal("0.12")))
    }

    @Test
    fun `should calculate gains and IRR for sold-out positions when no prices are returned`() {
        // Given - sold-out position where PriceRequest filters it out (zero quantity)
        // This tests the bug where early return on empty priceResponse skips gains calculation
        whenever(tokenService.bearerToken).thenReturn("Token Value")
        val asset = TestHelpers.createTestAsset("FULLY_SOLD", US.code)
        val assetInputs = setOf(TestHelpers.createTestAssetInput(US.code, asset.code))
        val position = TestHelpers.createTestPosition(asset, portfolio)

        // Simulate sold-out position with realized gains
        position.quantityValues = QuantityValues(purchased = BigDecimal.ZERO, sold = BigDecimal.ZERO)
        position.dateValues.opened = LocalDate.now().minusDays(400)
        position.dateValues.firstTransaction = LocalDate.now().minusDays(400)

        // Position has realized gains from historical trades
        val tradeMoneyValues =
            position.getMoneyValues(
                com.beancounter.common.model.Position.In.TRADE,
                portfolio.currency
            )
        tradeMoneyValues.realisedGain = BigDecimal("500.00")
        tradeMoneyValues.purchases = BigDecimal("1000.00")
        tradeMoneyValues.sales = BigDecimal("1500.00")

        // Add historical cash flows
        position.periodicCashFlows.cashFlows.add(
            com.beancounter.common.model
                .CashFlow(-1000.0, LocalDate.now().minusDays(400))
        )
        position.periodicCashFlows.cashFlows.add(
            com.beancounter.common.model
                .CashFlow(1500.0, LocalDate.now().minusDays(50))
        )

        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))

        whenever(fxUtils.buildRequest(any(), any())).thenReturn(FxRequest())
        // KEY: Empty price response because zero-quantity positions are filtered out
        whenever(priceService.getPrices(any(), any())).thenReturn(PriceResponse(emptyList()))
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val expectedRoi = BigDecimal("0.50") // 50% gain
        val mockMoneyValues = MoneyValues(portfolio.currency)
        mockMoneyValues.realisedGain = BigDecimal("500.00")
        mockMoneyValues.totalGain = BigDecimal("500.00")
        whenever(calculationSupport.calculateTradeMoneyValues(any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateBaseMoneyValues(any(), any())).thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculatePortfolioMoneyValues(any(), any()))
            .thenReturn(mockMoneyValues)
        whenever(calculationSupport.calculateRoi(any())).thenReturn(expectedRoi)
        whenever(irrCalculator.calculate(any())).thenReturn(0.55)

        // When
        val result = valuationService.value(positions, assetInputs)

        // Then - gains should still be calculated even with empty price response
        // Totals should be set
        assertThat(result.totals).isNotEmpty
        assertThat(result.totals[com.beancounter.common.model.Position.In.PORTFOLIO]).isNotNull

        // updateTotals should be called for gains calculation (3 times: trade/base/portfolio)
        verify(calculationSupport, org.mockito.kotlin.times(3))
            .updateTotals(any(), any(), org.mockito.kotlin.eq(expectedRoi), org.mockito.kotlin.eq(BigDecimal("0.55")))
    }
}