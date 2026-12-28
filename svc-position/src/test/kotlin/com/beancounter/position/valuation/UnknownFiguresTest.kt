package com.beancounter.position.valuation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.ClassificationClient
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioBreakdown
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.PriceData
import com.beancounter.common.model.QuantityValues
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.allocation.AllocationService
import com.beancounter.position.allocation.SectorExposureService
import com.beancounter.position.composite.AssetConfigClient
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.PositionIrr
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.marketvalue.FxUtils
import com.beancounter.position.marketvalue.Gains
import com.beancounter.position.marketvalue.MarketValue
import com.beancounter.position.marketvalue.PositionCalculationSupport
import com.beancounter.position.marketvalue.PositionValuationService
import com.beancounter.position.marketvalue.ValuationDataSource
import com.beancounter.position.networth.HoldingsChange
import com.beancounter.position.networth.NetWorthService
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A price that is not known makes what needs it unknown, never zero: the holding's own figures and
 * every total it is part of. All else is answered as usual.
 *
 * PRICED is 10 units that cost 1,000, now at 120 after 110. MISSING is 5 units that cost 500.
 */
class UnknownFiguresTest {
    private val dateUtils = DateUtils()
    private val portfolio: Portfolio = TestHelpers.createTestPortfolio("book")
    private val priced = asset("PRICED")
    private val missing = asset("MISSING").apply { assetCategory = AssetCategory("ETF", "ETF") }
    private val priceOfPriced = price(priced, close = "120", previousClose = "110")

    private val tokenService = mock<TokenService> { on { bearerToken } doReturn "token" }
    private val classificationClient =
        mock<ClassificationClient> { on { getClassifications(any()) } doReturn BulkClassificationResponse() }
    private val fxService =
        mock<FxService> { on { getRates(any(), any()) } doReturn FxResponse(FxPairResults(emptyMap())) }

    @Test
    fun `should not know what a holding without a price is worth, nor its gain and returns`() {
        val holding = valued(priceOfPriced).positions.values.single { it.asset == missing }

        Position.In.entries.map { holding.getMoneyValues(it) }.forEach {
            assertThat(
                listOf(it.marketValue, it.unrealisedGain, it.totalGain, it.gainOnDay, it.weight)
            ).containsOnlyNulls()
            assertThat(listOf(it.roi, it.irr, it.lifetimeIrr)).containsOnlyNulls()
            assertThat(
                it.priceData.copy(priceDate = VALUED_ON)
            ).isEqualTo(PriceData.unknown().copy(priceDate = VALUED_ON))
            assertThat(it.costValue).isEqualByComparingTo("500")
            assertThat(it.purchases).isEqualByComparingTo("500")
        }
    }

    @Test
    fun `should answer for the other holdings, but not for their share of an unknown total`() {
        val values =
            valued(priceOfPriced)
                .positions.values
                .single { it.asset == priced }
                .getMoneyValues(Position.In.PORTFOLIO)

        assertThat(values.marketValue).isEqualByComparingTo("1200")
        assertThat(values.totalGain).isEqualByComparingTo("200")
        assertThat(values.gainOnDay).isEqualByComparingTo("100")
        assertThat(values.weight).isNull()
    }

    @Test
    fun `should not total what misses a holding`() {
        val valued = valued(priceOfPriced)

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(listOf(total.marketValue, total.gain, total.irr, total.gainOnDay)).containsOnlyNulls()
        assertThat(total.getGainOnDayPercent()).isNull()
        assertThat(total.purchases).isEqualByComparingTo("1500")
    }

    @Test
    fun `should show the allocation's known parts beside those that miss a holding`() {
        val allocation = AllocationService(tokenService, fxService, mock()).calculateAllocation(valued(priceOfPriced))

        assertThat(allocation.totalValue).isNull()
        val equity = allocation.categoryBreakdown.getValue(AssetCategory.REPORT_EQUITY)
        assertThat(equity.marketValue).isEqualByComparingTo("1200")
        assertThat(equity.percentage).isNull()
        assertThat(allocation.categoryBreakdown.getValue(AssetCategory.REPORT_ETF).marketValue).isNull()
        assertThat(allocation.equityAllocation).isNull()
        assertThat(allocation.housingAllocation).isEqualByComparingTo("0")
    }

    @Test
    fun `should show the known sectors beside those that miss a holding`() {
        val sectors =
            SectorExposureService(
                mock {
                    on { getClassifications(any()) } doReturn emptyList()
                    on { getExposures(any()) } doReturn emptyList()
                }
            ).calculateSectorExposure(valued(priceOfPriced))

        assertThat(sectors.totalValue).isNull()
        assertThat(sectors.exposures.single().marketValue).isNull()
    }

    @Test
    fun `should not know the net worth, nor the row of the portfolio that holds it`() {
        val other = TestHelpers.createTestPortfolio("other").copy(marketValue = BigDecimal("300"))
        val positions = valued(priceOfPriced)
        positions.positions.values.forEach {
            it.portfolioBreakdown = listOf(PortfolioBreakdown(portfolio.id, "BOOK", "Book", BigDecimal.TEN))
        }
        val valuation = mock<Valuation> { on { getAggregatedPositions(any()) } doReturn PositionResponse(positions) }
        val configs = mock<AssetConfigClient> { on { findAll() } doReturn emptyList() }
        val change = HoldingsChange(mock(), fxService, tokenService, dateUtils)

        val netWorth =
            NetWorthService(valuation, configs, fxService, tokenService, change)
                .calculate(listOf(portfolio, other), DateUtils.TODAY, portfolio.currency.code)

        assertThat(listOf(netWorth.totalValue, netWorth.holdingsValue)).containsOnlyNulls()
        assertThat(listOf(netWorth.gainOnDay, netWorth.gainOnDayPercent, netWorth.weekChange)).containsOnlyNulls()
        assertThat(netWorth.classificationBreakdown.single().value).isNull()
        val (unknown, known) = netWorth.portfolios
        assertThat(unknown.value).isNull()
        assertThat(known.value).isEqualByComparingTo("300")
        assertThat(known.percentage).isNull()
    }

    @Test
    fun `should not know the change on day without the price before, but know the value`() {
        val valued = valued(priceOfPriced, TestHelpers.createTestMarketData(missing, BigDecimal("90")))

        val values =
            valued.positions.values
                .single { it.asset == missing }
                .getMoneyValues(Position.In.PORTFOLIO)
        assertThat(values.marketValue).isEqualByComparingTo("450")
        assertThat(values.gainOnDay).isNull()
        assertThat(listOf(values.priceData.previousClose, values.priceData.change)).containsOnlyNulls()
        assertThat(values.priceData.changePercent).isNull()
        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(total.marketValue).isEqualByComparingTo("1650")
        assertThat(listOf(total.gainOnDay, total.getGainOnDayPercent())).containsOnlyNulls()
    }

    @Test
    fun `should count no change on day for what has no market, as its value stands until stated again`() {
        val house = TestHelpers.createTestAsset("HOUSE", "PRIVATE")
        val valued =
            valued(
                priceOfPriced,
                TestHelpers.createTestMarketData(house, BigDecimal("90")),
                other = holding(house, "5", "500")
            )

        assertThat(valued.totals.getValue(Position.In.PORTFOLIO).gainOnDay).isEqualByComparingTo("100")
    }

    private fun valued(
        vararg prices: MarketData,
        other: Position = holding(missing, "5", "500")
    ): Positions {
        val priceService =
            mock<PriceService> { on { getPrices(any(), any()) } doReturn PriceResponse(prices.toList()) }
        val gains = Gains()
        val holdings = listOf(holding(priced, "10", "1000"), other)
        return PositionValuationService(
            marketValue = MarketValue(gains),
            gains = gains,
            dateUtils = dateUtils,
            positionIrr = PositionIrr(IrrCalculator(dateUtils = dateUtils)),
            valuationDataSource =
                ValuationDataSource(priceService, fxService, FxUtils(), classificationClient, tokenService),
            calculationSupport = PositionCalculationSupport()
        ).value(
            TestHelpers.createTestPositions(portfolio, holdings),
            holdings.map { AssetInput(it.asset.market.code, it.asset.code) }
        )
    }

    private fun asset(code: String): Asset = TestHelpers.createTestAsset(code, "US")

    private fun holding(
        asset: Asset,
        units: String,
        cost: String
    ): Position =
        TestHelpers.createTestPosition(asset, portfolio).apply {
            quantityValues = QuantityValues(purchased = BigDecimal(units))
            dateValues.opened = LocalDate.now().minusYears(1)
            moneyValues.values.forEach { it.bought(BigDecimal(cost)) }
        }

    private fun MoneyValues.bought(cost: BigDecimal) {
        purchases = cost
        costBasis = cost
        costValue = cost
    }

    private fun price(
        asset: Asset,
        close: String,
        previousClose: String
    ): MarketData =
        TestHelpers.createTestMarketData(asset, BigDecimal(close)).also { it.previousClose = BigDecimal(previousClose) }
}