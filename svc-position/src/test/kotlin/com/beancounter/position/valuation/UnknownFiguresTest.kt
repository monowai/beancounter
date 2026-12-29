package com.beancounter.position.valuation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.ClassificationClient
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.NetWorth
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.LeftOut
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
 * A price that is not known makes the holding's own figures unknown, never zero. Totals count what is
 * known, leave the holding out of every figure alike, and name it.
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
    fun `should total what is known and name what is left out`() {
        val beta = asset("BETA")
        val acme = asset("ACME")
        val valued =
            valued(
                price(beta, close = "9638", previousClose = "9600"),
                holdings = listOf(holding(beta, "10", "90000"), holding(acme, "5", "5000"))
            )

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(total.marketValue).isEqualByComparingTo("96380")
        assertThat(total.gain).isEqualByComparingTo("6380")
        assertThat(total.purchases).isEqualByComparingTo("90000")
        assertThat(total.gainOnDay).isEqualByComparingTo("380")
        assertThat(total.leftOut)
            .containsExactly(LeftOut(acme.id, acme.code, acme.name, LeftOut.Reason.NO_PRICE))
        assertThat(valued.getOrThrow(beta).getMoneyValues(Position.In.PORTFOLIO).weight).isEqualByComparingTo("1")
    }

    @Test
    fun `should count what was paid for a holding whose sale or dividend is not known, but not its gain`() {
        val figures =
            listOf<MoneyValues.() -> Unit>(
                {
                    sales = null
                    realisedGain = null
                },
                { dividends = null }
            )
        figures.forEach { forget ->
            val unrated = holding(missing, "5", "500").apply { moneyValues.values.forEach(forget) }
            val total =
                valued(
                    priceOfPriced,
                    price(missing, "120", "110"),
                    holdings = listOf(holding(priced, "10", "1000"), unrated)
                ).totals
                    .getValue(Position.In.PORTFOLIO)

            assertThat(total.purchases).isEqualByComparingTo("1500")
            assertThat(total.gain).isEqualByComparingTo("200")
            assertThat(total.leftOut.map { it.assetId }).containsExactly(missing.id)
        }
    }

    @Test
    fun `should know there was no income when cash at a rate not known is all there is`() {
        val account = cash("100")
        val total = valued(holdings = listOf(account)).totals.getValue(Position.In.PORTFOLIO)

        assertThat(total.marketValue).isNull()
        assertThat(total.income).isEqualByComparingTo("0")
        account.moneyValues.values.forEach { it.dividends = null }
        assertThat(valued(holdings = listOf(account)).totals.getValue(Position.In.PORTFOLIO).income).isNull()
    }

    @Test
    fun `should name an account whose interest came at a rate not known, and count the income of the others`() {
        val account = cash("100").apply { moneyValues.values.forEach { it.dividends = null } }
        val share =
            holding(
                priced,
                "10",
                "1000"
            ).apply { moneyValues.values.forEach { it.dividends = BigDecimal("7") } }
        val total =
            valued(priceOfPriced, onAccount(account), holdings = listOf(share, account))
                .totals
                .getValue(Position.In.PORTFOLIO)

        assertThat(total.marketValue).isEqualByComparingTo("1300")
        assertThat(total.income).isEqualByComparingTo("7")
        assertThat(total.leftOut.map { it.assetId to it.reason })
            .containsExactly(account.asset.id to LeftOut.Reason.NO_COST)
    }

    @Test
    fun `should not know a total when nothing it adds up is known`() {
        val total = valued().totals.getValue(Position.In.PORTFOLIO)

        assertThat(listOf(total.marketValue, total.purchases, total.gain, total.gainOnDay, total.irr))
            .containsOnlyNulls()
        assertThat(total.getGainOnDayPercent()).isNull()
        assertThat(total.leftOut.map { it.code }).containsExactlyInAnyOrder("PRICED", "MISSING")
    }

    @Test
    fun `should know the gain of what was sold beside a holding without a price`() {
        val sold = holding(asset("SOLD"), "0", "0")
        sold.moneyValues.values.forEach {
            it.purchases = BigDecimal("100")
            it.sales = BigDecimal("130")
            it.realisedGain = BigDecimal("30")
        }

        val total = valued(holdings = listOf(sold, holding(missing, "5", "500"))).totals.getValue(Position.In.PORTFOLIO)

        assertThat(listOf(total.marketValue, total.gainOnDay)).containsOnlyNulls()
        assertThat(total.gain).isEqualByComparingTo("30")
        assertThat(total.purchases).isEqualByComparingTo("100")
        assertThat(total.leftOut.map { it.code }).containsExactly("MISSING")
    }

    @Test
    fun `should count interest on cash as income`() {
        val account =
            cash("250").also {
                it.moneyValues.values.forEach { values ->
                    values.dividends = BigDecimal("30")
                }
            }
        val share = holding(priced, "10", "1000")
        share.moneyValues.values.forEach { it.dividends = BigDecimal("12") }

        val total =
            valued(priceOfPriced, onAccount(account), holdings = listOf(account, share))
                .totals
                .getValue(Position.In.PORTFOLIO)

        assertThat(total.income).isEqualByComparingTo("42")
        assertThat(total.gain).isEqualByComparingTo("212")
    }

    @Test
    fun `should know the income of a holding without a price, and the interest on cash beside it`() {
        val account = cash("250")
        val share = holding(missing, "5", "500")
        val held = listOf(account, share)
        val income = { valued(onAccount(account), holdings = held).totals.getValue(Position.In.PORTFOLIO).income }

        assertThat(income()).isEqualByComparingTo("0")
        share.moneyValues.values.forEach { it.dividends = BigDecimal("12") }
        assertThat(income()).isEqualByComparingTo("12")
        share.moneyValues.values.forEach { it.dividends = null }
        assertThat(income()).isNull()
        account.moneyValues.values.forEach { it.dividends = BigDecimal("30") }
        assertThat(income()).isEqualByComparingTo("30")
    }

    @Test
    fun `should total the cash and the holdings each on its own`() {
        val account = cash("250")

        val total =
            valued(onAccount(account), holdings = listOf(account, holding(missing, "5", "500")))
                .totals
                .getValue(Position.In.PORTFOLIO)

        assertThat(total.marketValue).isEqualByComparingTo("250")
        assertThat(total.cash).isEqualByComparingTo("250")
        assertThat(listOf(total.purchases, total.gain, total.gainOnDay)).containsOnlyNulls()
        // Nothing was earned, and that needs no price.
        assertThat(total.income).isEqualByComparingTo("0")
    }

    @Test
    fun `should know that a holding is worth nothing beside one without a price`() {
        val valued = valued(price(priced, close = "0", previousClose = "110"))
        valued.positions.values.forEach { it.portfolioBreakdown = listOf(inPortfolio(portfolio, "5")) }

        val allocation = AllocationService(tokenService, mock()).calculateAllocation(valued)
        assertThat(allocation.totalValue).isEqualByComparingTo("0")
        assertThat(allocation.categoryBreakdown.getValue(AssetCategory.REPORT_EQUITY).marketValue)
            .isEqualByComparingTo("0")
        assertThat(allocation.categoryBreakdown.getValue(AssetCategory.REPORT_ETF).marketValue).isNull()
        val netWorth = netWorth(valued, listOf(portfolio))
        assertThat(netWorth.totalValue).isEqualByComparingTo("0")
        assertThat(netWorth.leftOut.map { it.code }).containsExactly("MISSING")
    }

    private fun netWorth(
        positions: Positions,
        portfolios: List<Portfolio>
    ): NetWorth {
        val valuation = mock<Valuation> { on { getAggregatedPositions(any()) } doReturn PositionResponse(positions) }
        val configs = mock<AssetConfigClient> { on { findAll() } doReturn emptyList() }
        val change = HoldingsChange(mock(), fxService, tokenService, dateUtils)
        return NetWorthService(valuation, configs, fxService, tokenService, change, mock())
            .calculate(portfolios, DateUtils.TODAY, portfolio.currency.code)
    }

    @Test
    fun `should allocate what is known and name what each category leaves out`() {
        val allocation = AllocationService(tokenService, mock()).calculateAllocation(valued(priceOfPriced))

        assertThat(allocation.totalValue).isEqualByComparingTo("1200")
        assertThat(allocation.leftOut.map { it.code }).containsExactly("MISSING")
        val equity = allocation.categoryBreakdown.getValue(AssetCategory.REPORT_EQUITY)
        assertThat(equity.marketValue).isEqualByComparingTo("1200")
        assertThat(equity.percentage).isEqualByComparingTo("100")
        assertThat(equity.leftOut).isEmpty()
        val etf = allocation.categoryBreakdown.getValue(AssetCategory.REPORT_ETF)
        assertThat(listOf(etf.marketValue, etf.percentage)).containsOnlyNulls()
        assertThat(etf.leftOut.map { it.code }).containsExactly("MISSING")
        assertThat(allocation.equityAllocation).isEqualByComparingTo("100")
        assertThat(allocation.housingAllocation).isEqualByComparingTo("0")
    }

    @Test
    fun `should show the known part of a sector and name what it leaves out`() {
        val sectors =
            SectorExposureService(
                mock {
                    on { getClassifications(any()) } doReturn emptyList()
                    on { getExposures(any()) } doReturn emptyList()
                }
            ).calculateSectorExposure(valued(priceOfPriced))

        assertThat(sectors.totalValue).isEqualByComparingTo("1200")
        assertThat(sectors.leftOut.map { it.code }).containsExactly("MISSING")
        val sector = sectors.exposures.single()
        assertThat(sector.marketValue).isEqualByComparingTo("1200")
        assertThat(sector.percentage).isEqualByComparingTo("100")
        assertThat(sector.leftOut.map { it.code }).containsExactly("MISSING")
    }

    @Test
    fun `should show the known net worth, and the known part of the portfolio that misses a price`() {
        val other = TestHelpers.createTestPortfolio("other").copy(marketValue = BigDecimal("300"))
        val positions = valued(priceOfPriced)
        positions.getOrThrow(priced).portfolioBreakdown =
            listOf(inPortfolio(portfolio, "7.5"), inPortfolio(other, "2.5"))
        positions.getOrThrow(missing).portfolioBreakdown = listOf(inPortfolio(portfolio, "5"))

        val netWorth = netWorth(positions, listOf(portfolio, other))

        assertThat(netWorth.totalValue).isEqualByComparingTo("1200")
        assertThat(netWorth.holdingsValue).isEqualByComparingTo("1200")
        assertThat(netWorth.gainOnDay).isEqualByComparingTo("100")
        assertThat(netWorth.leftOut.map { it.code }).containsExactly("MISSING")
        val group = netWorth.classificationBreakdown.single()
        assertThat(group.value).isEqualByComparingTo("1200")
        assertThat(group.percentage).isEqualByComparingTo("100")
        assertThat(group.leftOut.map { it.code }).containsExactly("MISSING")
        val (partly, known) = netWorth.portfolios
        assertThat(partly.value).isEqualByComparingTo("900")
        assertThat(partly.percentage).isEqualByComparingTo("75")
        assertThat(listOf(partly.gainOnDay, partly.gainOnDayPercent)).containsOnlyNulls()
        assertThat(partly.leftOut.map { it.code }).containsExactly("MISSING")
        assertThat(known.value).isEqualByComparingTo("300")
        assertThat(known.percentage).isEqualByComparingTo("25")
        assertThat(known.leftOut).isEmpty()
    }

    @Test
    fun `should know what each portfolio has of what cancels out between them, when its price is known`() {
        val other = TestHelpers.createTestPortfolio("other")
        val account = cash("0")
        listOf(account to onAccount(account), holding(priced, "0", "0") to priceOfPriced).forEach { (held, price) ->
            held.portfolioBreakdown = listOf(inPortfolio(portfolio, "-25"), inPortfolio(other, "25"))
            val worth = price.close.multiply(BigDecimal("25"))

            val known = netWorth(valued(price, holdings = listOf(held)), listOf(portfolio, other))
            assertThat(known.totalValue).isEqualByComparingTo("0")
            assertThat(known.portfolios.map { it.value?.toDouble() })
                .containsExactly(-worth.toDouble(), worth.toDouble())

            val unknown = netWorth(valued(holdings = listOf(held)), listOf(portfolio, other))
            assertThat(unknown.totalValue).isEqualByComparingTo("0")
            assertThat(unknown.portfolios.map { it.value }).containsOnlyNulls()
            assertThat(unknown.portfolios.flatMap { it.leftOut }.map { it.reason })
                .containsExactly(LeftOut.Reason.NO_PRICE, LeftOut.Reason.NO_PRICE)
        }
    }

    private fun inPortfolio(
        holder: Portfolio,
        units: String
    ) = PortfolioBreakdown(holder.id, holder.code, holder.name, BigDecimal(units))

    @Test
    fun `should not know the change on day without the price before, but know the value, and name it`() {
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
        assertThat(total.gainOnDay).isEqualByComparingTo("100")
        assertThat(total.gainOnDayValue).isEqualByComparingTo("1200")
        assertThat(total.leftOut).containsExactly(LeftOut.of(missing, LeftOut.Reason.NO_CHANGE))
    }

    @Test
    fun `should leave out of the change on the day a holding whose price is more than ten days old, and name it`() {
        val valuedDaysAgo = { days: Long ->
            valued(
                priceOfPriced,
                TestHelpers
                    .createTestMarketData(missing, BigDecimal("90"), LocalDate.now().minusDays(days))
                    .also { it.previousClose = BigDecimal("80") }
            ).totals.getValue(Position.In.PORTFOLIO)
        }

        val recent = valuedDaysAgo(10)
        assertThat(recent.gainOnDay).isEqualByComparingTo("150")
        assertThat(recent.leftOut).isEmpty()
        val old = valuedDaysAgo(11)
        assertThat(old.marketValue).isEqualByComparingTo("1650")
        assertThat(old.gainOnDay).isEqualByComparingTo("100")
        assertThat(old.gainOnDayValue).isEqualByComparingTo("1200")
        assertThat(old.leftOut.map { it.assetId to it.reason })
            .containsExactly(missing.id to LeftOut.Reason.NO_CHANGE)
    }

    @Test
    fun `should count no change on day for what has no market, as its value stands until stated again`() {
        val house = TestHelpers.createTestAsset("HOUSE", "PRIVATE")
        val valued =
            valued(
                priceOfPriced,
                TestHelpers.createTestMarketData(house, BigDecimal("90")),
                holdings = listOf(holding(priced, "10", "1000"), holding(house, "5", "500"))
            )

        assertThat(valued.totals.getValue(Position.In.PORTFOLIO).gainOnDay).isEqualByComparingTo("100")
    }

    private fun valued(
        vararg prices: MarketData,
        holdings: List<Position> = listOf(holding(priced, "10", "1000"), holding(missing, "5", "500"))
    ): Positions {
        val priceService =
            mock<PriceService> { on { getPrices(any(), any()) } doReturn PriceResponse(prices.toList()) }
        val gains = Gains()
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

    private fun cash(balance: String): Position {
        val account = TestHelpers.createTestAsset("USD", "CASH")
        account.assetCategory = AssetCategory(AssetCategory.CASH, "Cash")
        return holding(account, balance, balance)
    }

    private fun onAccount(account: Position) = TestHelpers.createTestMarketData(account.asset, BigDecimal.ONE)

    private fun price(
        asset: Asset,
        close: String,
        previousClose: String
    ): MarketData =
        TestHelpers.createTestMarketData(asset, BigDecimal(close)).also { it.previousClose = BigDecimal(previousClose) }
}