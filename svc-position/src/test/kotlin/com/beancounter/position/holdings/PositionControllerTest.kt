package com.beancounter.position.holdings

import com.beancounter.client.FxService
import com.beancounter.client.services.PortfolioServiceClient
import com.beancounter.common.contracts.NetWorth
import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.input.TrustedTrnQuery
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Portfolio
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.allocation.AllocationService
import com.beancounter.position.allocation.SectorExposureService
import com.beancounter.position.networth.NetWorthService
import com.beancounter.position.utils.TestHelpers
import com.beancounter.position.valuation.AggregateValuationRequest
import com.beancounter.position.valuation.Valuation
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Test suite for PositionController to ensure proper position retrieval functionality.
 *
 * This class tests:
 * - Position retrieval by portfolio ID
 * - Position retrieval by portfolio code
 * - Position query functionality
 * - Request parameter handling
 * - Response formatting and validation
 *
 * Tests verify that the PositionController correctly handles
 * various position retrieval requests and returns appropriate responses.
 */
@ExtendWith(MockitoExtension::class)
class PositionControllerTest {
    @Mock
    private lateinit var portfolioServiceClient: PortfolioServiceClient

    @Mock
    private lateinit var valuationService: Valuation

    @Mock
    private lateinit var allocationService: AllocationService

    @Mock
    private lateinit var sectorExposureService: SectorExposureService

    @Mock
    private lateinit var fxService: FxService

    @Mock
    private lateinit var brokerPositionService: BrokerPositionService

    @Mock
    private lateinit var netWorthService: NetWorthService

    private lateinit var positionController: PositionController

    private lateinit var testPortfolio: Portfolio
    private lateinit var testPositionResponse: PositionResponse

    @BeforeEach
    fun setUp() {
        testPortfolio = TestHelpers.createTestPortfolio("test-portfolio")
        testPositionResponse = PositionResponse(TestHelpers.createTestPositions(testPortfolio))

        positionController =
            PositionController(
                portfolioServiceClient,
                allocationService,
                sectorExposureService,
                fxService,
                brokerPositionService,
                netWorthService
            )
        positionController.setValuationService(valuationService)
    }

    @Test
    fun `should return positions when retrieving by portfolio ID`() {
        // Given
        val portfolioId = "test-portfolio"
        val valuationDate = "2024-01-15"
        val value = true

        whenever(portfolioServiceClient.getPortfolioById(portfolioId)).thenReturn(testPortfolio)
        whenever(valuationService.getPositions(testPortfolio, valuationDate, value))
            .thenReturn(testPositionResponse)

        // When
        val result = positionController.byId(portfolioId, valuationDate, value)

        // Then
        assertThat(result).isNotNull()
        assertThat(result).isEqualTo(testPositionResponse)
        verify(portfolioServiceClient).getPortfolioById(portfolioId)
        verify(valuationService).getPositions(testPortfolio, valuationDate, value)
    }

    @Test
    fun `should return positions when retrieving by portfolio code`() {
        // Given
        val portfolioCode = "TEST"
        val valuationDate = "2024-01-15"
        val value = true

        whenever(portfolioServiceClient.getPortfolioByCode(portfolioCode)).thenReturn(testPortfolio)
        whenever(valuationService.getPositions(testPortfolio, valuationDate, value))
            .thenReturn(testPositionResponse)

        // When
        val result = positionController.get(portfolioCode, valuationDate, value)

        // Then
        assertThat(result).isNotNull()
        assertThat(result).isEqualTo(testPositionResponse)
        verify(portfolioServiceClient).getPortfolioByCode(portfolioCode)
        verify(valuationService).getPositions(testPortfolio, valuationDate, value)
    }

    @Test
    fun `should return positions when querying with transaction query`() {
        // Given
        val trnQuery =
            TrustedTrnQuery(
                portfolio = testPortfolio,
                assetId = "AAPL"
            )

        whenever(valuationService.build(trnQuery)).thenReturn(testPositionResponse)

        // When
        val result = positionController.query(trnQuery)

        // Then
        assertThat(result).isNotNull()
        assertThat(result).isEqualTo(testPositionResponse)
        verify(valuationService).build(trnQuery)
    }

    @Test
    fun `should handle different valuation dates for portfolio ID`() {
        // Given
        val portfolioId = "test-portfolio"
        val valuationDate = "2024-01-15"

        whenever(portfolioServiceClient.getPortfolioById(portfolioId)).thenReturn(testPortfolio)
        whenever(valuationService.getPositions(testPortfolio, valuationDate, true))
            .thenReturn(testPositionResponse)

        // When
        val result = positionController.byId(portfolioId, valuationDate, true)

        // Then
        assertThat(result).isNotNull()
        verify(valuationService).getPositions(testPortfolio, valuationDate, true)
    }

    @Test
    fun `should handle different valuation dates for portfolio code`() {
        // Given
        val portfolioCode = "TEST"
        val valuationDate = "2024-01-15"

        whenever(portfolioServiceClient.getPortfolioByCode(portfolioCode)).thenReturn(testPortfolio)
        whenever(valuationService.getPositions(testPortfolio, valuationDate, true))
            .thenReturn(testPositionResponse)

        // When
        val result = positionController.get(portfolioCode, valuationDate, true)

        // Then
        assertThat(result).isNotNull()
        verify(valuationService).getPositions(testPortfolio, valuationDate, true)
    }

    @Test
    fun `should handle value parameter correctly when set to false`() {
        // Given
        val portfolioId = "test-portfolio"
        val valuationDate = "2024-01-15"
        val value = false

        whenever(portfolioServiceClient.getPortfolioById(portfolioId)).thenReturn(testPortfolio)
        whenever(valuationService.getPositions(testPortfolio, valuationDate, value))
            .thenReturn(testPositionResponse)

        // When
        val result = positionController.byId(portfolioId, valuationDate, value)

        // Then
        assertThat(result).isNotNull()
        verify(valuationService).getPositions(testPortfolio, valuationDate, false)
    }

    @Test
    fun `should return aggregated positions for all portfolios`() {
        // Given
        val valuationDate = "2024-01-15"
        val portfolio2 = TestHelpers.createTestPortfolio("portfolio-2")
        val portfoliosResponse = PortfoliosResponse(listOf(testPortfolio, portfolio2))

        whenever(portfolioServiceClient.portfolios).thenReturn(portfoliosResponse)
        whenever(
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfoliosResponse.data, valuationDate, true)
            )
        ).thenReturn(testPositionResponse)

        // When
        val result =
            positionController.aggregated(
                valuationDate,
                true,
                PortfolioSelection(ids = null, codes = null),
                null
            )

        // Then
        assertThat(result).isNotNull()
        assertThat(result).isEqualTo(testPositionResponse)
        verify(portfolioServiceClient).portfolios
        verify(
            valuationService
        ).getAggregatedPositions(AggregateValuationRequest(portfoliosResponse.data, valuationDate, true))
    }

    @Test
    fun `should return aggregated positions with default valuation date`() {
        // Given
        val portfoliosResponse = PortfoliosResponse(listOf(testPortfolio))

        whenever(portfolioServiceClient.portfolios).thenReturn(portfoliosResponse)
        whenever(
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfoliosResponse.data, DateUtils.TODAY, true)
            )
        ).thenReturn(testPositionResponse)

        // When
        val result =
            positionController.aggregated(
                DateUtils.TODAY,
                true,
                PortfolioSelection(ids = null, codes = null),
                null
            )

        // Then
        assertThat(result).isNotNull()
        verify(
            valuationService
        ).getAggregatedPositions(AggregateValuationRequest(portfoliosResponse.data, DateUtils.TODAY, true))
    }

    @Test
    fun `should handle empty portfolios in aggregation`() {
        // Given
        val valuationDate = "2024-01-15"
        val emptyPortfoliosResponse = PortfoliosResponse(emptyList())
        val emptyPositionResponse = PositionResponse()

        whenever(portfolioServiceClient.portfolios).thenReturn(emptyPortfoliosResponse)
        whenever(
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(emptyPortfoliosResponse.data, valuationDate, true)
            )
        ).thenReturn(emptyPositionResponse)

        // When
        val result =
            positionController.aggregated(
                valuationDate,
                true,
                PortfolioSelection(ids = null, codes = null),
                null
            )

        // Then
        assertThat(result).isNotNull()
        assertThat(result.data.positions).isEmpty()
    }

    @Test
    fun `should pass target currency to aggregator (no FX round-trip)`() {
        // Given
        val valuationDate = "2024-01-15"
        val portfoliosResponse = PortfoliosResponse(listOf(testPortfolio))

        whenever(portfolioServiceClient.portfolios).thenReturn(portfoliosResponse)
        whenever(
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfoliosResponse.data, valuationDate, true, "SGD")
            )
        ).thenReturn(testPositionResponse)

        // When
        val result =
            positionController.aggregated(
                valuationDate,
                true,
                PortfolioSelection(ids = null, codes = null),
                "SGD"
            )

        // Then
        assertThat(result).isNotNull()
        // Aggregator now adopts targetCurrency on the synthesised context
        // portfolio — no post-aggregation conversion call needed.
        verify(allocationService, org.mockito.kotlin.never())
            .convertPositionsToCurrency(any(), any(), any())
    }

    @Test
    fun `should skip currency conversion when value is false`() {
        // Given
        val valuationDate = "2024-01-15"
        val portfoliosResponse = PortfoliosResponse(listOf(testPortfolio))

        whenever(portfolioServiceClient.portfolios).thenReturn(portfoliosResponse)
        whenever(
            valuationService.getAggregatedPositions(
                AggregateValuationRequest(portfoliosResponse.data, valuationDate, false, "SGD")
            )
        ).thenReturn(testPositionResponse)

        // When - value=false means no valuations, so no conversion applicable
        positionController.aggregated(valuationDate, false, PortfolioSelection(ids = null, codes = null), "SGD")

        // Then
        verify(allocationService, org.mockito.kotlin.never())
            .convertPositionsToCurrency(any(), any(), any())
    }

    @Test
    fun `should filter portfolios by codes when provided`() {
        // Given
        val valuationDate = "2024-01-15"
        val portfolio2 =
            Portfolio(
                id = "port-2",
                code = "PORT2",
                name = "Second Portfolio",
                currency = Currency("USD"),
                base = Currency("NZD")
            )
        val portfoliosResponse = PortfoliosResponse(listOf(testPortfolio, portfolio2))

        whenever(portfolioServiceClient.portfolios).thenReturn(portfoliosResponse)
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)

        // When - only request the test portfolio by its code
        val result =
            positionController.aggregated(
                valuationDate,
                true,
                PortfolioSelection(ids = null, codes = testPortfolio.code),
                null
            )

        // Then
        assertThat(result).isNotNull()
        // Verify that only the filtered portfolio was passed
        verify(valuationService).getAggregatedPositions(
            argThat {
                portfolios.size == 1 &&
                    portfolios.first().code == testPortfolio.code &&
                    this.valuationDate == valuationDate &&
                    value
            }
        )
    }

    /**
     * Aggregated `ids` filter takes precedence over `codes` and resolves
     * each id via `getPortfolioById` (mirrors the PR #906 allocation
     * pattern). Lets shared-plan callers disambiguate when two users own
     * portfolios with the same code (e.g. Mike's "SGD" vs Ruby's "SGD").
     */
    @Test
    fun `aggregated resolves ids via per-id fetch ignoring codes when both supplied`() {
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)

        positionController.aggregated(
            asAt = "2024-01-15",
            value = true,
            selection = PortfolioSelection(ids = "test-portfolio", codes = "SHOULD-IGNORE"),
            targetCurrency = null
        )

        verify(portfolioServiceClient).getPortfolioById("test-portfolio")
        val captor = org.mockito.kotlin.argumentCaptor<AggregateValuationRequest>()
        verify(valuationService).getAggregatedPositions(captor.capture())
        assertThat(captor.firstValue.portfolios.map { it.id }).containsExactly("test-portfolio")
    }

    @Test
    fun `aggregated skips ids that getPortfolioById rejects`() {
        whenever(portfolioServiceClient.portfolios).thenReturn(PortfoliosResponse(emptyList()))
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(portfolioServiceClient.getPortfolioById("not-visible"))
            .thenThrow(
                com.beancounter.common.exception
                    .BusinessException("Unable to find portfolio not-visible")
            )
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)

        positionController.aggregated(
            asAt = "2024-01-15",
            value = true,
            selection = PortfolioSelection(ids = "test-portfolio,not-visible", codes = null),
            targetCurrency = null
        )

        val captor = org.mockito.kotlin.argumentCaptor<AggregateValuationRequest>()
        verify(valuationService).getAggregatedPositions(captor.capture())
        assertThat(captor.firstValue.portfolios.map { it.id }).containsExactly("test-portfolio")
    }

    /**
     * Allocation must fetch by id (`getPortfolioById`) what the caller's own
     * `portfolios` list lacks: service-account callers like svc-retire hold no
     * portfolios of their own but must read another user's (shared
     * INDEPENDENCE_PLAN projection).
     */
    @Test
    fun `allocation fetches by id each portfolio that is not in the caller's own list`() {
        whenever(portfolioServiceClient.portfolios).thenReturn(PortfoliosResponse(emptyList()))
        val portfolio2 = TestHelpers.createTestPortfolio("portfolio-2")
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(portfolioServiceClient.getPortfolioById("portfolio-2")).thenReturn(portfolio2)
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)
        whenever(allocationService.calculateAllocation(any(), any())).thenReturn(
            com.beancounter.common.contracts
                .AllocationData()
        )

        positionController.allocation(asAt = "2024-01-15", ids = "test-portfolio,portfolio-2", targetCurrency = null)

        verify(portfolioServiceClient).getPortfolioById("test-portfolio")
        verify(portfolioServiceClient).getPortfolioById("portfolio-2")
        val captor = org.mockito.kotlin.argumentCaptor<AggregateValuationRequest>()
        verify(valuationService).getAggregatedPositions(captor.capture())
        assertThat(
            captor.firstValue.portfolios
                .map { it.id }
                .toSet()
        ).isEqualTo(setOf("test-portfolio", "portfolio-2"))
    }

    @Test
    fun `allocation skips ids that getPortfolioById rejects (caller cannot see them)`() {
        whenever(portfolioServiceClient.portfolios).thenReturn(PortfoliosResponse(emptyList()))
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(portfolioServiceClient.getPortfolioById("not-visible"))
            .thenThrow(
                com.beancounter.common.exception
                    .BusinessException("Unable to find portfolio not-visible")
            )
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)
        whenever(allocationService.calculateAllocation(any(), any())).thenReturn(
            com.beancounter.common.contracts
                .AllocationData()
        )

        positionController.allocation(asAt = "2024-01-15", ids = "test-portfolio,not-visible", targetCurrency = null)

        val captor = org.mockito.kotlin.argumentCaptor<AggregateValuationRequest>()
        verify(valuationService).getAggregatedPositions(captor.capture())
        assertThat(captor.firstValue.portfolios.map { it.id }).containsExactly("test-portfolio")
    }

    @Test
    fun `allocation falls back to caller portfolios when no ids supplied`() {
        val portfoliosResponse = PortfoliosResponse(listOf(testPortfolio))
        whenever(portfolioServiceClient.portfolios).thenReturn(portfoliosResponse)
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)
        whenever(allocationService.calculateAllocation(any(), any())).thenReturn(
            com.beancounter.common.contracts
                .AllocationData()
        )

        positionController.allocation(asAt = "2024-01-15", ids = null, targetCurrency = null)

        verify(portfolioServiceClient).portfolios
        val captor = org.mockito.kotlin.argumentCaptor<AggregateValuationRequest>()
        verify(valuationService).getAggregatedPositions(captor.capture())
        assertThat(captor.firstValue.portfolios.map { it.id }).containsExactly("test-portfolio")
    }

    @Test
    fun `should return an empty allocation without valuing when no portfolio is visible`() {
        whenever(portfolioServiceClient.getPortfolioById("not-visible"))
            .thenThrow(BusinessException("Unable to find portfolio not-visible"))

        val result = positionController.allocation(asAt = "2024-01-15", ids = "not-visible", targetCurrency = "SGD")

        assertThat(result).isEqualTo(
            com.beancounter.common.contracts
                .AllocationResponse()
        )
        verify(valuationService, never()).getAggregatedPositions(any())
    }

    @Test
    fun `should convert the allocation when the target currency differs from the allocation currency`() {
        val usdAllocation =
            com.beancounter.common.contracts
                .AllocationData(currency = "USD")
        val sgdAllocation =
            com.beancounter.common.contracts
                .AllocationData(currency = "SGD")
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)
        whenever(allocationService.calculateAllocation(any(), any())).thenReturn(usdAllocation)
        whenever(allocationService.convertCurrency(usdAllocation, "SGD", fxService, "2024-01-15"))
            .thenReturn(sgdAllocation)

        val result = positionController.allocation(asAt = "2024-01-15", ids = "test-portfolio", targetCurrency = "SGD")

        assertThat(result.data).isEqualTo(sgdAllocation)
    }

    @Test
    fun `should not convert the allocation when it is already in the target currency`() {
        val sgdAllocation =
            com.beancounter.common.contracts
                .AllocationData(currency = "SGD")
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(valuationService.getAggregatedPositions(any()))
            .thenReturn(testPositionResponse)
        whenever(allocationService.calculateAllocation(any(), any())).thenReturn(sgdAllocation)

        val result = positionController.allocation(asAt = "2024-01-15", ids = "test-portfolio", targetCurrency = "sgd")

        assertThat(result.data).isEqualTo(sgdAllocation)
        verify(allocationService, never()).convertCurrency(any(), any(), any(), any())
    }

    @Test
    fun `should return 400 when currency is missing`() {
        // BusinessException maps to HTTP 400 via GlobalExceptionHandler.
        assertThatThrownBy {
            positionController.netWorth(
                asAt = "2024-01-15",
                selection = PortfolioSelection(ids = null, codes = null),
                currency = " "
            )
        }.isInstanceOf(BusinessException::class.java)
            .hasMessageContaining("currency")

        verify(netWorthService, never()).calculate(any(), any(), any(), any())
    }

    @Test
    fun `should calculate net worth for resolved portfolios in the requested currency`() {
        val expected = NetWorth(asAt = "2024-01-15", currency = "SGD")
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(netWorthService.calculate(any(), eq("2024-01-15"), eq("SGD"), any())).thenReturn(expected)

        val result =
            positionController.netWorth(
                asAt = "2024-01-15",
                selection = PortfolioSelection(ids = "test-portfolio", codes = null),
                currency = "SGD"
            )

        assertThat(result.data).isEqualTo(expected)
        val captor = org.mockito.kotlin.argumentCaptor<Collection<Portfolio>>()
        verify(netWorthService).calculate(captor.capture(), eq("2024-01-15"), eq("SGD"), eq(false))
        assertThat(captor.firstValue.map { it.id }).containsExactly("test-portfolio")
    }

    @Test
    fun `should calculate net worth at live prices when asked`() {
        val expected = NetWorth(asAt = "2024-01-15", currency = "SGD")
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(netWorthService.calculate(any(), any(), any(), eq(true))).thenReturn(expected)

        val result =
            positionController.netWorth(
                asAt = "2024-01-15",
                selection = PortfolioSelection(ids = "test-portfolio", codes = null),
                currency = "SGD",
                live = true
            )

        assertThat(result.data).isEqualTo(expected)
    }

    @Test
    fun `should aggregate positions at live prices when asked`() {
        whenever(portfolioServiceClient.getPortfolioById("test-portfolio")).thenReturn(testPortfolio)
        whenever(valuationService.getAggregatedPositions(argThat { live }))
            .thenReturn(testPositionResponse)

        val result =
            positionController.aggregated(
                asAt = "2024-01-15",
                value = true,
                selection = PortfolioSelection(ids = "test-portfolio", codes = null),
                targetCurrency = null,
                live = true
            )

        assertThat(result).isEqualTo(testPositionResponse)
    }

    @Test
    fun `should return 404 when none of the requested portfolio ids resolve`() {
        // NotFoundException maps to HTTP 404 via GlobalExceptionHandler.
        whenever(portfolioServiceClient.getPortfolioById("not-visible"))
            .thenThrow(BusinessException("Unable to find portfolio not-visible"))

        assertThatThrownBy {
            positionController.netWorth(
                asAt = "2024-01-15",
                selection = PortfolioSelection(ids = "not-visible", codes = null),
                currency = "SGD"
            )
        }.isInstanceOf(NotFoundException::class.java)
            .hasMessageContaining("None of the requested portfolios are visible")

        verify(netWorthService, never()).calculate(any(), any(), any(), any())
    }
}