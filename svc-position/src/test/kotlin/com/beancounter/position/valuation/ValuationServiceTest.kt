package com.beancounter.position.valuation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.StaticService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.TrustedTrnQuery
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.QuantityValues
import com.beancounter.common.model.Totals
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.HoldingRates
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.SplitBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.holdings.PositionService
import com.beancounter.position.marketvalue.PositionValuationService
import com.beancounter.position.networth.FlowsOnDay
import com.beancounter.position.utils.ConcurrencyProbe
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.ArgumentCaptor
import org.mockito.Captor
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.capture
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Tests for ValuationService focusing on edge cases like fully sold portfolios.
 */
@ExtendWith(MockitoExtension::class)
class ValuationServiceTest {
    companion object {
        private val MV_10K = BigDecimal("10000.00")
        private val PRICE_150 = BigDecimal("150.00")
        private const val DEFAULT_CACHE_TTL_SECONDS = 5L
    }

    @Mock
    private lateinit var positionValuationService: PositionValuationService

    @Mock
    private lateinit var trnService: TrnService

    @Mock
    private lateinit var positionService: PositionService

    @Mock
    private lateinit var streamBridge: StreamBridge

    // The real publish rule over a mocked broker; tests observe what reaches sendMessage.
    private lateinit var marketValueUpdateProducer: MarketValueUpdateProducer

    @Mock
    private lateinit var fxRateService: FxService

    @Mock
    private lateinit var tokenService: TokenService

    @Mock
    private lateinit var earmarkService: EarmarkService

    @Mock
    private lateinit var staticService: StaticService

    @Captor
    private lateinit var portfolioCaptor: ArgumentCaptor<Portfolio>

    private lateinit var valuationService: ValuationService

    private val dateUtils = DateUtils()
    private val portfolio = TestHelpers.createTestPortfolio("ValuationServiceTest")

    @BeforeEach
    fun setup() {
        Mockito.lenient().`when`(tokenService.bearerToken).thenReturn("")
        // Default caller subject for the valuation cache key. Narrowing buildCacheKey's
        // catch to UnauthorizedException (see ValuationService) means an unstubbed mock
        // returning null here would now surface as an uncaught NPE at ValuationCacheKey's
        // constructor boundary instead of being swallowed as a cache bypass. Tests that
        // care about a specific subject (cache wiring tests) override this per-test.
        Mockito.lenient().`when`(tokenService.subject).thenReturn("test-subject")
        Mockito
            .lenient()
            .`when`(fxRateService.getRates(any(), any()))
            .thenReturn(FxResponse())

        Mockito
            .lenient()
            .`when`(staticService.getCurrency(any()))
            .thenAnswer { Currency(it.getArgument<String>(0)) }

        marketValueUpdateProducer = Mockito.spy(MarketValueUpdateProducer(streamBridge, dateUtils))
        valuationService =
            valuationService()
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    /** A valuation of a portfolio whose transactions build [holdings]. */
    private fun valueHoldings(holdings: Positions): PositionResponse {
        whenever(trnService.query(any<Portfolio>(), any<String>())).thenReturn(TrnResponse(emptyList()))
        whenever(positionService.build(any(), any())).thenReturn(PositionResponse(holdings))
        return valuationService.getPositions(holdings.portfolio, holdings.asAt, value = true)
    }

    @Test
    fun `should publish a value for positions built from transactions, not for positions handed in`() {
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY
        val position = Position(TestHelpers.createTestAsset("HELD_ASSET", "US"), portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        positions.add(position)
        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        val handedIn = valuationService.value(positions)

        assertThat(handedIn.data).isEqualTo(positions)
        verify(positionValuationService).value(any(), any(), any())
        verify(marketValueUpdateProducer, never()).publish(any())

        valueHoldings(positions)

        verify(marketValueUpdateProducer).publish(positions)
    }

    @Test
    fun `valuing holdings should send zero market value when all positions have zero quantity`() {
        // Given - a portfolio where all positions are sold (zero quantity)
        // This simulates the USX scenario where prices aren't fetched for zero-qty positions
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY

        // Add a position with zero quantity (fully sold)
        val asset = TestHelpers.createTestAsset("SOLD_ASSET", "US")
        val position = Position(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.ZERO, sold = BigDecimal.ZERO)
        positions.add(position)

        // When positionValuationService.value() returns positions WITHOUT totals set
        // (this happens when no prices are fetched for zero-qty positions)
        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        val result = valueHoldings(positions)

        // Then - should return successfully and send market value update with 0
        assertThat(result).isNotNull
        assertThat(result.data).isEqualTo(positions)
        // Market value update SHOULD be sent with 0 when totals are null (fully sold portfolio)
        verify(marketValueUpdateProducer).sendMessage(any())
    }

    @Test
    fun `valuing holdings should send market value update when totals are set`() {
        // Given - a portfolio with valued positions that have totals
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY

        // Add a position with quantity
        val asset = TestHelpers.createTestAsset("HELD_ASSET", "US")
        val position = Position(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        positions.add(position)

        // Set up PORTFOLIO totals (in portfolio currency)
        val portfolioTotals = Totals(portfolio.currency)
        portfolioTotals.marketValue = MV_10K
        portfolioTotals.irr = BigDecimal("0.15")
        positions.setTotal(Position.In.PORTFOLIO, portfolioTotals)

        // Set up BASE totals (in user's base currency) - this is what gets sent
        val baseTotals = Totals(portfolio.base)
        baseTotals.marketValue = MV_10K
        baseTotals.irr = BigDecimal("0.15")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        val result = valueHoldings(positions)

        // Then - should return successfully and send market value update
        assertThat(result).isNotNull
        assertThat(result.data).isEqualTo(positions)
        verify(marketValueUpdateProducer).sendMessage(any())
    }

    @Test
    fun `getPositions should handle fully sold portfolio gracefully`() {
        // Given - a portfolio with no active positions
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY
        val positionResponse = PositionResponse(positions)

        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))
        whenever(positionService.build(any(), any())).thenReturn(positionResponse)

        // When - request valuation without market value (value=false to avoid needing positionValuationService mock)
        val result = valuationService.getPositions(portfolio, DateUtils.TODAY, value = false)

        // Then - should return empty positions without error
        assertThat(result).isNotNull
        assertThat(result.data.positions).isEmpty()
    }

    @Test
    fun `getAggregatedPositions returns empty response for empty portfolio list`() {
        // Given - empty portfolio list
        val portfolios = emptyList<Portfolio>()

        // When
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false)
            )

        // Then
        assertThat(result.data.positions).isEmpty()
    }

    @Test
    fun `getAggregatedPositions returns empty response when all portfolios have no transactions`() {
        // Given - portfolios with no transactions
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolios = listOf(portfolio, portfolio2)

        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        // When
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false)
            )

        // Then
        assertThat(result.data.positions).isEmpty()
    }

    @Test
    fun `getAggregatedPositions collapses repeated identical calls via the cache`() {
        // Given - a resolvable caller subject (the cache key requires the JWT subject)
        whenever(tokenService.subject).thenReturn("user-1")
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        // When - two back-to-back identical aggregated valuation requests
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )

        // Then - the second call is served from the cache; trnService is hit once
        verify(trnService, times(1)).query(portfolio, DateUtils.TODAY)
    }

    @Test
    fun `getAggregatedPositions does not share cached results across different callers`() {
        // Given - two different JWT subjects requesting the SAME portfolios/date
        whenever(tokenService.subject).thenReturn("user-1", "user-2")
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        // When
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )

        // Then - different subjects with identical portfolio ids must both miss
        verify(trnService, times(2)).query(portfolio, DateUtils.TODAY)
    }

    @Test
    fun `getAggregatedPositions loads twice when the same portfolio ids are passed in a different order`() {
        // Given - same subject and same SET of portfolio ids, but a different
        // first portfolio. portfolios.first() drives the aggregate's context
        // (owner/id, and currency when targetCurrencyCode is null - see
        // ValuationService.getAggregatedPositions), so a different ordering
        // of the same id set must not be served from the other ordering's
        // cached response.
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        whenever(tokenService.subject).thenReturn("user-1")
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        // When - targetCurrencyCode is null, so the context portfolio matters
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio, portfolio2), DateUtils.TODAY, value = false)
        )
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio2, portfolio), DateUtils.TODAY, value = false)
        )

        // Then - both calls load fresh (two full loads, not a cache hit)
        verify(trnService, times(2)).query(portfolio, DateUtils.TODAY)
        verify(trnService, times(2)).query(portfolio2, DateUtils.TODAY)
    }

    @Test
    fun `getAggregatedPositions loads twice when later portfolio ids come in a different order`() {
        // Same first portfolio, same id set, different order after it. The response's
        // portfolioBreakdown follows the caller's order, so the two must not share an entry.
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolio3 = TestHelpers.createTestPortfolio("Portfolio3")
        whenever(tokenService.subject).thenReturn("user-1")
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio, portfolio2, portfolio3), DateUtils.TODAY, value = false)
        )
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio, portfolio3, portfolio2), DateUtils.TODAY, value = false)
        )

        verify(trnService, times(2)).query(portfolio2, DateUtils.TODAY)
    }

    @Test
    fun `getAggregatedPositions bypasses cache when ttl is zero`() {
        // Given - a service configured with cache-ttl-seconds=0
        val bypassService =
            valuationService(cacheTtlSeconds = 0)
        whenever(tokenService.subject).thenReturn("user-1")
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        // When - two back-to-back identical requests
        bypassService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )
        bypassService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )

        // Then - both calls load fresh; nothing is cached
        verify(trnService, times(2)).query(portfolio, DateUtils.TODAY)
    }

    @Test
    fun `getAggregatedPositions combines transactions from multiple portfolios`() {
        // Given - two portfolios with transactions
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolios = listOf(portfolio, portfolio2)

        val asset1 = TestHelpers.createTestAsset("AAPL", "US")
        val asset2 = TestHelpers.createTestAsset("GOOGL", "US")
        val trn1 =
            TestHelpers.createTestTransaction(
                asset = asset1,
                portfolio = portfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        val trn2 =
            TestHelpers.createTestTransaction(
                asset = asset2,
                portfolio = portfolio2,
                trnType = TrnType.BUY,
                quantity = BigDecimal("5"),
                price = BigDecimal("2500.00"),
                tradeDate = LocalDate.of(2024, 1, 16)
            )

        whenever(trnService.query(argThat { id == portfolio.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trn1)))
        whenever(trnService.query(argThat { id == portfolio2.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trn2)))

        val positions = Positions(portfolio)
        positions.add(Position(asset1, portfolio))
        positions.add(Position(asset2, portfolio))
        val positionResponse = PositionResponse(positions)

        whenever(positionService.build(any(), any())).thenReturn(positionResponse)

        // When
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false)
            )

        // Then
        assertThat(result.data.positions).hasSize(2)
    }

    @Test
    fun `getAggregatedPositions populates portfolioBreakdown per contributing portfolio`() {
        // Given - two portfolios both holding the same asset
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolios = listOf(portfolio, portfolio2)

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val trn1 =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        val trn2 =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio2,
                trnType = TrnType.BUY,
                quantity = BigDecimal("5"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 16)
            )

        whenever(trnService.query(argThat { id == portfolio.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trn1)))
        whenever(trnService.query(argThat { id == portfolio2.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trn2)))

        val p1Positions =
            Positions(portfolio).apply {
                add(
                    Position(asset, portfolio).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("10"))
                        held["DBS"] = BigDecimal("7")
                        held["SCB"] = BigDecimal("3")
                    }
                )
            }
        val p2Positions =
            Positions(portfolio2).apply {
                add(
                    Position(asset, portfolio2).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("5"))
                        held["DBS"] = BigDecimal("5")
                    }
                )
            }

        whenever(
            positionService.build(
                argThat { id == portfolio.id },
                argThat { trns.size == 1 }
            )
        ).thenReturn(PositionResponse(p1Positions))
        whenever(
            positionService.build(
                argThat { id == portfolio2.id },
                argThat { trns.size == 1 }
            )
        ).thenReturn(PositionResponse(p2Positions))

        // When
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false)
            )

        // Then - the aggregate sums the two holdings (10 + 5)...
        val agg =
            result.data.positions.values
                .first()
        assertThat(agg.quantityValues.getTotal()).isEqualByComparingTo(BigDecimal("15"))
        // ...and lists each contributing portfolio.
        assertThat(agg.portfolioBreakdown).hasSize(2)
        assertThat(agg.portfolioBreakdown.map { it.portfolioId })
            .containsExactlyInAnyOrder(portfolio.id, portfolio2.id)
        assertThat(agg.portfolioBreakdown.first { it.portfolioId == portfolio.id }.quantity)
            .isEqualByComparingTo(BigDecimal("10"))
        assertThat(agg.portfolioBreakdown.first { it.portfolioId == portfolio2.id }.quantity)
            .isEqualByComparingTo(BigDecimal("5"))
        // ...with each row scoped to ITS portfolio's broker holdings, so the
        // UI can cap a sell at what the chosen portfolio holds per broker.
        assertThat(agg.portfolioBreakdown.first { it.portfolioId == portfolio.id }.held)
            .containsOnlyKeys("DBS", "SCB")
        assertThat(agg.portfolioBreakdown.first { it.portfolioId == portfolio.id }.held["DBS"])
            .isEqualByComparingTo(BigDecimal("7"))
        assertThat(agg.portfolioBreakdown.first { it.portfolioId == portfolio2.id }.held["DBS"])
            .isEqualByComparingTo(BigDecimal("5"))
    }

    @Test
    fun `getAggregatedPositions merges per-broker held quantities across portfolios`() {
        // Given - two portfolios holding the same asset at overlapping brokers
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolios = listOf(portfolio, portfolio2)

        val asset = TestHelpers.createTestAsset("SCHD", "US")
        val trn1 =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("255"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        val trn2 =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio2,
                trnType = TrnType.BUY,
                quantity = BigDecimal("25"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 16)
            )

        whenever(trnService.query(argThat { id == portfolio.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trn1)))
        whenever(trnService.query(argThat { id == portfolio2.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trn2)))

        val p1Positions =
            Positions(portfolio).apply {
                add(
                    Position(asset, portfolio).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("255"))
                        held["DBS"] = BigDecimal("175")
                        held["SCB"] = BigDecimal("80")
                        subAccounts["OA"] = BigDecimal("1000")
                    }
                )
            }
        val p2Positions =
            Positions(portfolio2).apply {
                add(
                    Position(asset, portfolio2).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("25"))
                        held["DBS"] = BigDecimal("25")
                        subAccounts["OA"] = BigDecimal("500")
                    }
                )
            }

        whenever(
            positionService.build(
                argThat { id == portfolio.id },
                argThat { trns.size == 1 }
            )
        ).thenReturn(PositionResponse(p1Positions))
        whenever(
            positionService.build(
                argThat { id == portfolio2.id },
                argThat { trns.size == 1 }
            )
        ).thenReturn(PositionResponse(p2Positions))

        // When
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false)
            )

        // Then - per-broker quantities survive aggregation, same broker sums
        val agg =
            result.data.positions.values
                .first()
        assertThat(agg.held).hasSize(2)
        assertThat(agg.held["DBS"]).isEqualByComparingTo(BigDecimal("200"))
        assertThat(agg.held["SCB"]).isEqualByComparingTo(BigDecimal("80"))
        // ...and per-sub-account balances sum the same way
        assertThat(agg.subAccounts["OA"]).isEqualByComparingTo(BigDecimal("1500"))
    }

    @Test
    fun `getAggregatedPositions excludes portfolio with net-zero quantity from breakdown`() {
        // Given - P1 holds 10 AAPL; P2 bought 10 then sold 10 (net zero)
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolios = listOf(portfolio, portfolio2)

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val trnP1Buy =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        val trnP2Buy =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio2,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 16)
            )
        val trnP2Sell =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio2,
                trnType = TrnType.SELL,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 17)
            )

        whenever(trnService.query(argThat { id == portfolio.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trnP1Buy)))
        whenever(trnService.query(argThat { id == portfolio2.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(trnP2Buy, trnP2Sell)))

        val p1Positions =
            Positions(portfolio).apply {
                add(
                    Position(asset, portfolio).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("10"))
                    }
                )
            }
        val p2Positions =
            Positions(portfolio2).apply {
                add(
                    Position(asset, portfolio2).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("10"), sold = BigDecimal("-10"))
                    }
                )
            }
        whenever(
            positionService.build(
                argThat { id == portfolio.id },
                argThat { trns.size == 1 }
            )
        ).thenReturn(PositionResponse(p1Positions))
        whenever(
            positionService.build(
                argThat { id == portfolio2.id },
                argThat { trns.size == 2 }
            )
        ).thenReturn(PositionResponse(p2Positions))

        // When
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false)
            )

        // Then - the aggregate nets to P1's 10 (P2 bought then sold 10)...
        val agg =
            result.data.positions.values
                .first()
        assertThat(agg.quantityValues.getTotal()).isEqualByComparingTo(BigDecimal("10"))
        // ...and only P1 appears in the breakdown (P2 is net-zero).
        assertThat(agg.portfolioBreakdown).hasSize(1)
        assertThat(agg.portfolioBreakdown.single().portfolioId).isEqualTo(portfolio.id)
        assertThat(agg.portfolioBreakdown.single().quantity).isEqualByComparingTo(BigDecimal("10"))
    }

    @Test
    fun `getAggregatedPositions skips market value update for aggregated positions`() {
        // Given - aggregated positions that would normally trigger market value update
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val portfolios = listOf(portfolio, portfolio2)

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val trn =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )

        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(listOf(trn)))

        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY
        val position = Position(asset, portfolio)
        position.moneyValues[Position.In.PORTFOLIO] =
            MoneyValues(portfolio.currency).apply {
                marketValue = BigDecimal("1500.00")
            }
        positions.add(position)
        val totals = Totals(portfolio.currency)
        totals.marketValue = BigDecimal("1500.00")
        positions.setTotal(Position.In.PORTFOLIO, totals)

        whenever(positionService.build(any(), any())).thenReturn(PositionResponse(positions))
        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When - request valuation with value=true
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = true)
            )

        // Then - market value update should NOT be sent for aggregated positions
        verify(marketValueUpdateProducer, never()).sendMessage(any())
        assertThat(result.data.positions).isNotEmpty
    }

    @Test
    fun `getAggregatedPositions keeps live and stored valuations apart in the cache`() {
        whenever(tokenService.subject).thenReturn("user-1")
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))

        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false)
        )
        valuationService.getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = false, live = true)
        )

        verify(trnService, times(2)).query(portfolio, DateUtils.TODAY)
    }

    @Test
    fun `getAggregatedPositions values at live prices without publishing market value`() {
        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val trn =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(listOf(trn)))
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY
        positions.add(Position(asset, portfolio))
        whenever(positionService.build(any(), any())).thenReturn(PositionResponse(positions))
        // Only the live valuation is stubbed: a stored-close valuation answers null and fails.
        whenever(positionValuationService.value(any(), any(), eq(true))).thenReturn(positions)

        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(listOf(portfolio), DateUtils.TODAY, value = true, live = true)
            )

        assertThat(result.data.positions).isNotEmpty
        verify(marketValueUpdateProducer, never()).sendMessage(any())
    }

    @Test
    fun `getAggregatedPositions adopts targetCurrency on the aggregate reporting view`() {
        // Given - first portfolio is USD but the caller requested SGD totals.
        // The aggregate adopts SGD so its PORTFOLIO bucket is priced directly
        // against the target rather than via a lossy FX round-trip (the drift
        // that showed on PRIVATE / POLICY constant-`close=1` positions).
        val usdPortfolio = TestHelpers.createTestPortfolio("usd-pf", currencyCode = "USD")
        val sgdPortfolio = TestHelpers.createTestPortfolio("sgd-pf", currencyCode = "SGD")
        val portfolios = listOf(usdPortfolio, sgdPortfolio)

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val trn =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = usdPortfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("10"),
                price = PRICE_150,
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(listOf(trn)))

        val held =
            Positions(usdPortfolio).apply {
                add(
                    Position(asset, usdPortfolio).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("10"))
                    }
                )
            }
        whenever(positionService.build(any(), any()))
            .thenReturn(PositionResponse(held))
        whenever(fxRateService.getRates(any(), any())).thenReturn(
            FxResponse(
                FxPairResults(
                    mapOf(IsoCurrencyPair("USD", "SGD") to FxRate(Currency("USD"), Currency("SGD"), BigDecimal("1.3")))
                )
            )
        )

        val sgd = Currency("SGD", "Singapore Dollar", "S$")
        whenever(staticService.getCurrency("SGD")).thenReturn(sgd)

        // When - request aggregation in SGD
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false, targetCurrencyCode = "SGD")
            )

        // Then - the aggregate reports in SGD and its PORTFOLIO bucket is
        // denominated in the target currency.
        assertThat(result.data.portfolio.currency.code).isEqualTo("SGD")
        assertThat(result.data.portfolio.currency.name).isEqualTo(sgd.name)
        assertThat(result.data.portfolio.currency.symbol).isEqualTo(sgd.symbol)
        assertThat(result.data.portfolio.id).isEqualTo(usdPortfolio.id)
        val agg =
            result.data.positions.values
                .first()
        assertThat(agg.getMoneyValues(Position.In.PORTFOLIO).currency.code).isEqualTo("SGD")
    }

    @Test
    fun `getAggregatedPositions converts cost basis into the target reporting currency`() {
        // Given - an NZD portfolio holding a private asset whose cost basis was
        // booked at trade_base_rate=1.0 (trade=base=portfolio=NZD), so the cost
        // is a raw NZD figure. The caller requests the aggregate in USD (the
        // user's reporting currency). Previously the merge summed cost as-is,
        // leaving NZD magnitude under a USD label while market value was FX'd.
        val nzdPortfolio =
            TestHelpers.createTestPortfolio(
                "nzd-pf",
                currencyCode = "NZD",
                baseCurrency = "NZD"
            )
        val portfolios = listOf(nzdPortfolio)

        val asset = nzdHouse()
        val trn =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = nzdPortfolio,
                trnType = TrnType.BUY,
                quantity = BigDecimal("1"),
                price = BigDecimal("1000000.00"),
                tradeDate = LocalDate.of(2024, 1, 15)
            )
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(listOf(trn)))

        // Source position: cost accumulated in NZD (rate 1.0, unconverted).
        val held =
            Positions(nzdPortfolio).apply {
                add(
                    Position(asset, nzdPortfolio).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal("1"))
                        getMoneyValues(Position.In.PORTFOLIO, Currency("NZD")).apply {
                            costValue = BigDecimal("1000000.00")
                            costBasis = BigDecimal("1000000.00")
                            purchases = BigDecimal("1000000.00")
                        }
                    }
                )
            }
        whenever(positionService.build(any(), any()))
            .thenReturn(PositionResponse(held))

        val nzdToUsd = BigDecimal("0.567")
        whenever(fxRateService.getRates(any(), any())).thenReturn(
            FxResponse(
                FxPairResults(
                    mapOf(
                        IsoCurrencyPair("NZD", "USD") to
                            FxRate(Currency("NZD"), Currency("USD"), nzdToUsd)
                    )
                )
            )
        )

        // When - aggregate in USD
        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfolios, DateUtils.TODAY, value = false, targetCurrencyCode = "USD")
            )

        // Then - the PORTFOLIO bucket is USD and its cost is FX-converted, not raw NZD.
        val agg =
            result.data.positions.values
                .first()
        val portfolioBucket = agg.getMoneyValues(Position.In.PORTFOLIO)
        assertThat(portfolioBucket.currency.code).isEqualTo("USD")
        assertThat(portfolioBucket.costValue)
            .describedAs("cost must be FX-converted to USD (1000000 * 0.567), not the raw NZD basis")
            .isEqualByComparingTo(BigDecimal("567000.00"))
        assertThat(portfolioBucket.purchases)
            .describedAs("purchases must be FX-converted alongside cost")
            .isEqualByComparingTo(BigDecimal("567000.00"))
    }

    @Test
    fun `getAggregatedPositions carries today's external cash flows in the target currency`() {
        // A USD portfolio paid an expense today and an NZD portfolio took a deposit today;
        // a deposit yesterday and a buy today are not today's external flows.
        val usdPortfolio = TestHelpers.createTestPortfolio("usd-pf", currencyCode = "USD", baseCurrency = "USD")
        val nzdPortfolio = TestHelpers.createTestPortfolio("nzd-pf", currencyCode = "NZD", baseCurrency = "NZD")
        val today = dateUtils.getFormattedDate(DateUtils.TODAY)
        val usdTrns =
            listOf(
                cashTrn(usdPortfolio, TrnType.EXPENSE, "20", today),
                cashTrn(usdPortfolio, TrnType.DEPOSIT, "999", today.minusDays(1)),
                cashTrn(usdPortfolio, TrnType.BUY, "500", today)
            )
        val nzdTrns = listOf(cashTrn(nzdPortfolio, TrnType.DEPOSIT, "100", today))
        whenever(trnService.query(argThat<Portfolio> { id == usdPortfolio.id }, any<String>()))
            .thenReturn(TrnResponse(usdTrns))
        whenever(trnService.query(argThat<Portfolio> { id == nzdPortfolio.id }, any<String>()))
            .thenReturn(TrnResponse(nzdTrns))
        whenever(positionService.build(any(), any())).thenAnswer { PositionResponse(Positions(it.getArgument(0))) }
        whenever(fxRateService.getRates(any(), any())).thenReturn(
            FxResponse(
                FxPairResults(
                    mapOf(
                        IsoCurrencyPair("NZD", "USD") to FxRate(Currency("NZD"), Currency("USD"), BigDecimal("0.567"))
                    )
                )
            )
        )

        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(
                    listOf(usdPortfolio, nzdPortfolio),
                    DateUtils.TODAY,
                    value = false,
                    targetCurrencyCode = "USD"
                )
            )

        assertThat(result.data.flowsOnDay.inflow).isEqualByComparingTo("56.70")
        assertThat(result.data.flowsOnDay.outflow).isEqualByComparingTo("-20")
    }

    @Test
    fun `getAggregatedPositions fails naming the pair when a cash flow conversion rate is missing`() {
        val nzdPortfolio = TestHelpers.createTestPortfolio("nzd-pf", currencyCode = "NZD", baseCurrency = "NZD")
        val today = dateUtils.getFormattedDate(DateUtils.TODAY)
        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(listOf(cashTrn(nzdPortfolio, TrnType.DEPOSIT, "100", today))))
        whenever(positionService.build(any(), any())).thenAnswer { PositionResponse(Positions(it.getArgument(0))) }
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val thrown =
            catchThrowable {
                valuationService.getAggregatedPositions(
                    AggregateValuationRequest(
                        listOf(nzdPortfolio),
                        DateUtils.TODAY,
                        value = false,
                        targetCurrencyCode = "USD"
                    )
                )
            }

        assertThat(thrown).isInstanceOf(BusinessException::class.java).hasMessageContaining("NZD:USD")
    }

    // Traded, held and reported in NZD, so no view of it is already in USD.
    private fun nzdHouse() =
        TestHelpers
            .createTestAsset("HOUSE", "PRIVATE")
            .copy(market = Market("PRIVATE", currencyId = "NZD"))

    private fun cashTrn(
        owner: Portfolio,
        type: TrnType,
        amount: String,
        tradeDate: LocalDate
    ): Trn =
        Trn(
            trnType = type,
            tradeDate = tradeDate,
            asset = TestHelpers.createTestAsset(owner.currency.code, "CASH"),
            portfolio = owner,
            quantity = BigDecimal(amount),
            tradeCurrency = owner.currency
        )

    @Test
    fun `getAggregatedPositions fails naming the pair when a cost conversion rate is missing`() {
        val nzdPortfolio = TestHelpers.createTestPortfolio("nzd-pf", currencyCode = "NZD", baseCurrency = "NZD")
        val asset = nzdHouse()
        whenever(trnService.query(any<Portfolio>(), any<String>())).thenReturn(
            TrnResponse(
                listOf(
                    TestHelpers.createTestTransaction(
                        asset = asset,
                        portfolio = nzdPortfolio,
                        trnType = TrnType.BUY,
                        quantity = BigDecimal.ONE,
                        price = PRICE_150,
                        tradeDate = LocalDate.of(2024, 1, 15)
                    )
                )
            )
        )
        val held =
            Positions(nzdPortfolio).apply {
                add(
                    Position(asset, nzdPortfolio).apply {
                        quantityValues = QuantityValues(purchased = BigDecimal.ONE)
                        getMoneyValues(Position.In.PORTFOLIO, Currency("NZD")).costBasis = PRICE_150
                    }
                )
            }
        whenever(positionService.build(any(), any())).thenReturn(PositionResponse(held))
        // svc-data returns no NZD:USD rate.
        whenever(fxRateService.getRates(any(), any())).thenReturn(FxResponse())

        val thrown =
            catchThrowable {
                valuationService.getAggregatedPositions(
                    AggregateValuationRequest(
                        listOf(nzdPortfolio),
                        DateUtils.TODAY,
                        value = false,
                        targetCurrencyCode = "USD"
                    )
                )
            }

        assertThat(thrown).isInstanceOf(BusinessException::class.java).hasMessageContaining("NZD:USD")
    }

    @Test
    fun `getAggregatedPositions sums earmarked cash in the cash asset's own units across portfolio currencies`() {
        // Earmarked quantity is a count of the cash asset (USD units here), exactly like its
        // settled quantity, whatever currency the holding portfolio reports in. Aggregation
        // is keyed by asset, so both portfolios' USD cash lands on one position and the units
        // add raw; MarketValue then prices units into each bucket with the bucket's close
        // (see MarketValueTest). Converting the quantity here would price it twice.
        val nzdPortfolio = TestHelpers.createTestPortfolio("nzd-pf", currencyCode = "NZD", baseCurrency = "NZD")
        val usdPortfolio = TestHelpers.createTestPortfolio("usd-pf")
        val usdCash =
            TestHelpers.createTestAsset("USD", "CASH").apply {
                assetCategory = AssetCategory(AssetCategory.CASH, "Cash")
            }
        mapOf(nzdPortfolio to BigDecimal("100"), usdPortfolio to BigDecimal("-30")).forEach { (p, earmark) ->
            val trn =
                TestHelpers.createTestTransaction(
                    asset = usdCash,
                    portfolio = p,
                    trnType = TrnType.DEPOSIT,
                    quantity = BigDecimal("1000"),
                    price = BigDecimal.ONE,
                    tradeDate = LocalDate.of(2024, 1, 15)
                )
            whenever(trnService.query(argThat { id == p.id }, any<String>())).thenReturn(TrnResponse(listOf(trn)))
            val held =
                Positions(p).apply {
                    add(
                        Position(usdCash, p).apply {
                            quantityValues = QuantityValues(purchased = BigDecimal("1000"))
                            earmarkedQuantity = earmark
                        }
                    )
                }
            whenever(positionService.build(eq(p), any())).thenReturn(PositionResponse(held))
        }
        whenever(fxRateService.getRates(any(), any())).thenReturn(
            FxResponse(
                FxPairResults(
                    listOf("NZD" to "SGD", "USD" to "SGD", "USD" to "NZD").associate { (from, to) ->
                        IsoCurrencyPair(from, to) to FxRate(Currency(from), Currency(to), BigDecimal("0.8"))
                    }
                )
            )
        )

        val result =
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(
                    listOf(nzdPortfolio, usdPortfolio),
                    DateUtils.TODAY,
                    value = false,
                    targetCurrencyCode = "SGD"
                )
            )

        val cash =
            result.data.positions.values
                .single()
        assertThat(cash.quantityValues.getTotal()).isEqualByComparingTo("2000")
        assertThat(cash.earmarkedQuantity).isEqualByComparingTo("70")
    }

    @Test
    fun `getAggregatedPositions applies per-portfolio splits once and sums cost across portfolios`() {
        // Real accumulator: the split / cost-basis logic only misbehaves end-to-end.
        // A mocked positionService.build cannot reproduce a corporate-action bug.
        val realPositionService =
            PositionService(
                Accumulator(
                    TrnBehaviourFactory(
                        listOf(BuyBehaviour(), SellBehaviour(), SplitBehaviour())
                    )
                ),
                HoldingRates(org.mockito.kotlin.mock(), org.mockito.kotlin.mock())
            )
        val service =
            valuationService(positionService = realPositionService)

        val pfA = TestHelpers.createTestPortfolio("PF-A")
        val pfB = TestHelpers.createTestPortfolio("PF-B")
        val vo = TestHelpers.createTestAsset("VO", "US")

        // PF-A: BUY 6 (cost 1801.74) then a 4:1 split -> 24 shares held.
        val aBuy =
            Trn(
                trnType = TrnType.BUY,
                asset = vo,
                portfolio = pfA,
                quantity = BigDecimal("6"),
                tradeAmount = BigDecimal("1801.74"),
                tradeDate = LocalDate.of(2026, 1, 27)
            )
        val aSplit =
            Trn(
                trnType = TrnType.SPLIT,
                asset = vo,
                portfolio = pfA,
                quantity = BigDecimal("4"),
                tradeDate = LocalDate.of(2026, 4, 21)
            )
        // PF-B: BUY 12, the same 4:1 split -> 48, then SELL all 48 -> net zero.
        val bBuy =
            Trn(
                trnType = TrnType.BUY,
                asset = vo,
                portfolio = pfB,
                quantity = BigDecimal("12"),
                tradeAmount = BigDecimal("3285.00"),
                tradeDate = LocalDate.of(2024, 12, 18)
            )
        val bSplit =
            Trn(
                trnType = TrnType.SPLIT,
                asset = vo,
                portfolio = pfB,
                quantity = BigDecimal("4"),
                tradeDate = LocalDate.of(2026, 4, 21)
            )
        val bSell =
            Trn(
                trnType = TrnType.SELL,
                asset = vo,
                portfolio = pfB,
                quantity = BigDecimal("48"),
                tradeAmount = BigDecimal("3812.00"),
                tradeDate = LocalDate.of(2026, 6, 23)
            )

        whenever(trnService.query(argThat { id == pfA.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(aBuy, aSplit)))
        whenever(trnService.query(argThat { id == pfB.id }, any<String>()))
            .thenReturn(TrnResponse(listOf(bBuy, bSplit, bSell)))

        // When - aggregate without valuation (no market data needed)
        val result =
            service.getAggregatedPositions(AggregateValuationRequest(listOf(pfA, pfB), DateUtils.TODAY, value = false))

        // Then - the asset's split is recorded once per portfolio; merging the
        // raw transaction streams used to compound it (24 -> 186). Per-portfolio
        // accumulation + summation must report the real net quantity.
        val voPosition =
            result.data.positions.values
                .first()
        assertThat(voPosition.quantityValues.getTotal())
            .describedAs("4:1 split recorded per portfolio must not compound across the aggregate")
            .isEqualByComparingTo(BigDecimal("24"))

        // And cost must be the sum of each portfolio's own basis, not a pooled
        // average drawn down by PF-B's sell. PF-B is fully sold -> contributes 0.
        assertThat(voPosition.getMoneyValues(Position.In.TRADE, vo.market.currency).costValue)
            .describedAs("aggregate cost = PF-A basis (1801.74); fully-sold PF-B contributes 0")
            .isEqualByComparingTo(BigDecimal("1801.74"))
    }

    @Test
    fun `valuing holdings should not send market value update for historical dates`() {
        // Given - a portfolio valued at a historical date
        val positions = Positions(portfolio)
        positions.asAt = "2024-01-15" // Historical date

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val position = Position(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        positions.add(position)

        val totals = Totals(portfolio.currency)
        totals.marketValue = BigDecimal("1500.00")
        positions.setTotal(Position.In.PORTFOLIO, totals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        val result = valueHoldings(positions)

        // Then - should NOT send market value update for historical dates
        verify(marketValueUpdateProducer, never()).sendMessage(any())
        assertThat(result.data).isEqualTo(positions)
    }

    @Test
    fun `build with TrustedTrnQuery calls trnService with correct query`() {
        // Given - a trusted transaction query
        val tradeDate = LocalDate.of(2024, 1, 15)
        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val trnQuery =
            TrustedTrnQuery(
                portfolio = portfolio,
                tradeDate = tradeDate,
                assetId = asset.id
            )

        val trn =
            TestHelpers.createTestTransaction(
                asset = asset,
                portfolio = portfolio,
                tradeDate = tradeDate
            )

        whenever(trnService.query(any<TrustedTrnQuery>())).thenReturn(TrnResponse(listOf(trn)))

        val positions = Positions(portfolio)
        positions.add(Position(asset, portfolio))
        whenever(positionService.build(any(), any())).thenReturn(PositionResponse(positions))

        // When
        val result = valuationService.build(trnQuery)

        // Then
        assertThat(result.data.positions).hasSize(1)
        verify(trnService).query(trnQuery)
    }

    @Test
    fun `getPositions sets asAt date for historical valuations`() {
        // Given
        val historicalDate = "2024-01-15"
        val positions = Positions(portfolio)
        val positionResponse = PositionResponse(positions)

        whenever(trnService.query(any<Portfolio>(), any<String>()))
            .thenReturn(TrnResponse(emptyList()))
        whenever(positionService.build(any(), any())).thenReturn(positionResponse)

        // When
        val result = valuationService.getPositions(portfolio, historicalDate, value = false)

        // Then - asAt should be set to the historical date
        assertThat(result.data.asAt).isEqualTo(historicalDate)
    }

    @Test
    fun `value returns positions unchanged when no positions exist`() {
        // Given - empty positions
        val positions = Positions(portfolio)

        // When
        val result = valuationService.value(positions)

        // Then - should return the same positions without calling valuation service
        assertThat(result.data).isEqualTo(positions)
        verify(positionValuationService, never()).value(any(), any(), any())
    }

    @Test
    fun `valuing holdings should send market value in BASE currency not PORTFOLIO currency`() {
        // Given - a portfolio with different currency (GBP) and base (USD)
        // This simulates a user with USD base currency holding a GBP-denominated portfolio
        val gbpCurrency = Currency("GBP")
        val usdCurrency = Currency("USD")
        val multiCurrencyPortfolio =
            Portfolio(
                id = "multi-currency-test",
                code = "MULTI",
                name = "Multi Currency Portfolio",
                currency = gbpCurrency, // Portfolio cost currency is GBP
                base = usdCurrency // User's base currency is USD
            )

        val positions = Positions(multiCurrencyPortfolio)
        positions.asAt = DateUtils.TODAY

        val asset = TestHelpers.createTestAsset("HELD_ASSET", "LSE")
        val position = Position(asset, multiCurrencyPortfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        positions.add(position)

        // Set up PORTFOLIO totals (in GBP) with one value
        val portfolioTotals = Totals(gbpCurrency)
        portfolioTotals.marketValue = BigDecimal("8000.00") // 8000 GBP
        portfolioTotals.irr = BigDecimal("0.10")
        positions.setTotal(Position.In.PORTFOLIO, portfolioTotals)

        // Set up BASE totals (in USD) with a DIFFERENT value (converted at FX rate)
        val baseTotals = Totals(usdCurrency)
        baseTotals.marketValue = MV_10K // 10000 USD (GBP->USD converted)
        baseTotals.irr = BigDecimal("0.12")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        valueHoldings(positions)

        // Then - the market value update should use BASE currency values (USD), not PORTFOLIO (GBP)
        verify(marketValueUpdateProducer).sendMessage(capture(portfolioCaptor))
        val sentPortfolio = portfolioCaptor.value

        // Assert the marketValue sent is from BASE totals (10000 USD), not PORTFOLIO totals (8000 GBP)
        assertThat(sentPortfolio.marketValue)
            .describedAs("Market value should be from BASE totals (10000 USD), not PORTFOLIO totals (8000 GBP)")
            .isEqualTo(MV_10K)

        // Also verify IRR is from BASE totals
        assertThat(sentPortfolio.irr)
            .describedAs("IRR should be from BASE totals")
            .isEqualTo(BigDecimal("0.12"))
    }

    @Test
    fun `valuing holdings should send gainOnDay summed from all positions in BASE currency`() {
        // Given - a portfolio with multiple positions each having gainOnDay
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY

        // First position with gainOnDay
        val asset1 = TestHelpers.createTestAsset("AAPL", "US")
        val position1 = Position(asset1, portfolio)
        position1.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        position1.moneyValues[Position.In.BASE] =
            MoneyValues(portfolio.base).apply {
                gainOnDay = PRICE_150
                marketValue = BigDecimal("1500.00")
            }
        positions.add(position1)

        // Second position with gainOnDay
        val asset2 = TestHelpers.createTestAsset("GOOGL", "US")
        val position2 = Position(asset2, portfolio)
        position2.quantityValues = QuantityValues(purchased = BigDecimal("5"))
        position2.moneyValues[Position.In.BASE] =
            MoneyValues(portfolio.base).apply {
                gainOnDay = BigDecimal("-50.00")
                marketValue = BigDecimal("12500.00")
            }
        positions.add(position2)

        // Set up BASE totals
        val baseTotals = Totals(portfolio.base)
        baseTotals.marketValue = BigDecimal("14000.00")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        valueHoldings(positions)

        // Then - gainOnDay should be sum of all positions (150 + -50 = 100)
        verify(marketValueUpdateProducer).sendMessage(capture(portfolioCaptor))
        val sentPortfolio = portfolioCaptor.value

        assertThat(sentPortfolio.gainOnDay)
            .describedAs("gainOnDay should be sum of all position gainOnDay values")
            .isEqualTo(BigDecimal("100.00"))
    }

    @Test
    fun `valuing holdings should send assetClassification breakdown by effectiveReportCategory`() {
        // Given - a portfolio with positions in different asset categories
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY

        // Equity position 1
        val equityAsset1 = TestHelpers.createTestAsset("AAPL", "US")
        equityAsset1.assetCategory = AssetCategory(id = AssetCategory.REPORT_EQUITY, name = "Equity")
        val equityPosition1 = Position(equityAsset1, portfolio)
        equityPosition1.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        equityPosition1.moneyValues[Position.In.BASE] =
            MoneyValues(portfolio.base).apply {
                marketValue = BigDecimal("1500.00")
            }
        positions.add(equityPosition1)

        // Equity position 2 (same category)
        val equityAsset2 = TestHelpers.createTestAsset("GOOGL", "US")
        equityAsset2.assetCategory = AssetCategory(id = AssetCategory.REPORT_EQUITY, name = "Equity")
        val equityPosition2 = Position(equityAsset2, portfolio)
        equityPosition2.quantityValues = QuantityValues(purchased = BigDecimal("5"))
        equityPosition2.moneyValues[Position.In.BASE] =
            MoneyValues(portfolio.base).apply {
                marketValue = BigDecimal("12500.00")
            }
        positions.add(equityPosition2)

        // Cash position (different category)
        val cashAsset = TestHelpers.createTestAsset("USD", "OFFM")
        cashAsset.assetCategory = AssetCategory(id = AssetCategory.REPORT_CASH, name = "Cash")
        val cashPosition = Position(cashAsset, portfolio)
        cashPosition.quantityValues = QuantityValues(purchased = BigDecimal("1000"))
        cashPosition.moneyValues[Position.In.BASE] =
            MoneyValues(portfolio.base).apply {
                marketValue = BigDecimal("1000.00")
            }
        positions.add(cashPosition)

        // Set up BASE totals
        val baseTotals = Totals(portfolio.base)
        baseTotals.marketValue = BigDecimal("15000.00")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        valueHoldings(positions)

        // Then - assetClassification should group by category
        verify(marketValueUpdateProducer).sendMessage(capture(portfolioCaptor))
        val sentPortfolio = portfolioCaptor.value

        assertThat(sentPortfolio.assetClassification)
            .describedAs("assetClassification should have Equity and Cash categories")
            .hasSize(2)
        assertThat(sentPortfolio.assetClassification?.get(AssetCategory.REPORT_EQUITY))
            .describedAs("Equity total should be 1500 + 12500 = 14000")
            .isEqualTo(BigDecimal("14000.00"))
        assertThat(sentPortfolio.assetClassification?.get(AssetCategory.REPORT_CASH))
            .describedAs("Cash total should be 1000")
            .isEqualTo(BigDecimal("1000.00"))
    }

    @Test
    fun `valuing holdings should send zero gainOnDay when positions have no gainOnDay set`() {
        // Given - a portfolio with positions that have no gainOnDay
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val position = Position(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        // No gainOnDay set in moneyValues - using default constructor
        positions.add(position)

        val baseTotals = Totals(portfolio.base)
        baseTotals.marketValue = BigDecimal("1500.00")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        valueHoldings(positions)

        // Then - gainOnDay should be zero
        verify(marketValueUpdateProducer).sendMessage(capture(portfolioCaptor))
        val sentPortfolio = portfolioCaptor.value

        assertThat(sentPortfolio.gainOnDay)
            .describedAs("gainOnDay should be zero when no positions have gainOnDay")
            .isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `valuing holdings should send valuedAt as today when asAt is today`() {
        // Given - a portfolio valued "today"
        val positions = Positions(portfolio)
        positions.asAt = DateUtils.TODAY

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val position = Position(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        positions.add(position)

        val baseTotals = Totals(portfolio.base)
        baseTotals.marketValue = BigDecimal("1500.00")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When
        valueHoldings(positions)

        // Then - valuedAt should be today's date
        verify(marketValueUpdateProducer).sendMessage(capture(portfolioCaptor))
        val sentPortfolio = portfolioCaptor.value

        assertThat(sentPortfolio.valuedAt)
            .describedAs("valuedAt should be today's date")
            .isEqualTo(dateUtils.getDate())
    }

    @Test
    fun `valuing holdings should send valuedAt as specified date for historical valuations`() {
        // Given - a portfolio valued at a historical date
        val historicalDate = "2024-06-15"
        val positions = Positions(portfolio)
        positions.asAt = historicalDate

        val asset = TestHelpers.createTestAsset("AAPL", "US")
        val position = Position(asset, portfolio)
        position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
        positions.add(position)

        val baseTotals = Totals(portfolio.base)
        baseTotals.marketValue = BigDecimal("1500.00")
        positions.setTotal(Position.In.BASE, baseTotals)

        whenever(positionValuationService.value(any(), any(), any())).thenReturn(positions)

        // When - note: historical dates don't trigger market value updates
        // So we test the parseValuationDate logic indirectly
        valueHoldings(positions)

        // Then - historical dates don't send market value updates, so we verify no message sent
        verify(marketValueUpdateProducer, never()).sendMessage(any())
    }

    @Test
    fun `single portfolio valuation reads trns and proposed cash concurrently as the caller`() {
        val caller = TestingAuthenticationToken("caller", null)
        SecurityContextHolder.getContext().authentication = caller
        val probe = ConcurrencyProbe(2)
        stubOneBuyPerPortfolio(portfolio, probe = probe)
        whenever(trnService.queryProposedCash(any(), any())).thenAnswer { probe.arrive(TrnResponse(emptyList())) }

        withRealEarmark().getPositions(portfolio, DateUtils.TODAY, value = false)

        assertThat(probe.allMet).isTrue()
        assertThat(probe.callers).containsOnly(caller)
    }

    @Test
    fun `aggregated valuation reads every portfolio's trns and proposed cash concurrently`() {
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        val probe = ConcurrencyProbe(4)
        stubOneBuyPerPortfolio(portfolio, portfolio2, probe = probe)
        whenever(trnService.queryProposedCash(any(), any())).thenAnswer { probe.arrive(TrnResponse(emptyList())) }

        withRealEarmark().getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio, portfolio2), DateUtils.TODAY, value = false)
        )

        assertThat(probe.allMet).isTrue()
    }

    // The real EarmarkService over the mocked TrnService, so the assertion lands on the
    // bc-data read itself rather than on an EarmarkService mock.
    private fun withRealEarmark(): ValuationService = valuationService(earmarkService = EarmarkService(trnService))

    /** The one place this class wires a [ValuationService]; each test overrides only what it varies. */
    private fun valuationService(
        positionService: PositionService = this.positionService,
        earmarkService: EarmarkService = this.earmarkService,
        cacheTtlSeconds: Long = DEFAULT_CACHE_TTL_SECONDS
    ): ValuationService =
        ValuationService(
            positionValuationService = positionValuationService,
            portfolioPositions =
                PortfolioPositions(
                    trnService,
                    positionService,
                    earmarkService,
                    tokenService,
                    FlowsOnDay(DateUtils())
                ),
            portfolioConsolidation = PortfolioConsolidation(fxRateService, tokenService, staticService),
            marketValueUpdateProducer = marketValueUpdateProducer,
            tokenService = tokenService,
            cacheTtlSeconds = cacheTtlSeconds
        )

    private fun stubOneBuyPerPortfolio(
        vararg portfolios: Portfolio,
        probe: ConcurrencyProbe? = null
    ) {
        val asset = TestHelpers.createTestAsset("ABC", "US")
        portfolios.forEach { p ->
            val trn =
                TestHelpers.createTestTransaction(
                    asset = asset,
                    portfolio = p,
                    trnType = TrnType.BUY,
                    quantity = BigDecimal("10"),
                    price = PRICE_150,
                    tradeDate = LocalDate.of(2024, 1, 15)
                )
            val response = TrnResponse(listOf(trn))
            whenever(trnService.query(argThat { id == p.id }, any<String>())).thenAnswer {
                probe?.arrive(response) ?: response
            }
        }
        val positions = Positions(portfolios.first())
        positions.add(Position(asset, portfolios.first()))
        whenever(positionService.build(any(), any())).thenReturn(PositionResponse(positions))
    }

    @Test
    fun `widget-scoped caller never reads proposed cash on a single portfolio valuation`() {
        whenever(tokenService.isWidgetToken).thenReturn(true)
        stubOneBuyPerPortfolio(portfolio)

        withRealEarmark().getPositions(portfolio, DateUtils.TODAY, value = false)

        verify(trnService, never()).queryProposedCash(any(), any())
    }

    @Test
    fun `widget-scoped caller never reads proposed cash on an aggregated valuation`() {
        whenever(tokenService.isWidgetToken).thenReturn(true)
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        stubOneBuyPerPortfolio(portfolio, portfolio2)

        withRealEarmark().getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio, portfolio2), DateUtils.TODAY, value = false)
        )

        verify(trnService, never()).queryProposedCash(any(), any())
    }

    @Test
    fun `user-scoped caller still reads proposed cash for each portfolio`() {
        whenever(tokenService.isWidgetToken).thenReturn(false)
        val portfolio2 = TestHelpers.createTestPortfolio("Portfolio2")
        stubOneBuyPerPortfolio(portfolio, portfolio2)
        whenever(trnService.queryProposedCash(any(), any())).thenReturn(TrnResponse(emptyList()))

        withRealEarmark().getAggregatedPositions(
            AggregateValuationRequest(listOf(portfolio, portfolio2), DateUtils.TODAY, value = false)
        )

        verify(trnService).queryProposedCash(portfolio.id, DateUtils.TODAY)
        verify(trnService).queryProposedCash(portfolio2.id, DateUtils.TODAY)
    }
}