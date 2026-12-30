package com.beancounter.position.allocation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.AllocationData
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.position.composite.AssetConfigClient
import com.beancounter.position.composite.PrivateAssetConfigDto
import com.beancounter.position.composite.SubAccountDto
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal

/**
 * Unit tests for [AllocationService].
 */
@ExtendWith(MockitoExtension::class)
class AllocationServiceTest {
    @Mock
    private lateinit var tokenService: TokenService

    @Mock
    private lateinit var fxService: FxService

    @Mock
    private lateinit var assetConfigClient: AssetConfigClient

    private lateinit var allocationService: AllocationService

    @BeforeEach
    fun setUp() {
        allocationService = AllocationService(tokenService, assetConfigClient)
    }

    @Test
    fun `calculateAllocation splits composite position into liquid and non-liquid via subaccount flags`() {
        val sgd = Currency("SGD")
        val portfolio = TestHelpers.createTestPortfolio(currencyCode = "SGD", baseCurrency = "SGD")

        val cpfAsset =
            TestHelpers.createTestAsset(code = "userA.CPF", marketCode = "PRIVATE").apply {
                assetCategory = AssetCategory(id = "POLICY", name = "Retirement Fund")
            }
        val cpf = Position(cpfAsset, portfolio)
        cpf.subAccounts["OA"] = BigDecimal("145000")
        cpf.subAccounts["SA"] = BigDecimal("78000")
        cpf.subAccounts["MA"] = BigDecimal("58000")
        cpf.moneyValues[Position.In.PORTFOLIO] =
            MoneyValues(sgd).apply { marketValue = BigDecimal("281000") }

        val positions = TestHelpers.createTestPositions(portfolio, listOf(cpf))
        positions.totals[Position.In.PORTFOLIO] =
            Totals(currency = sgd, marketValue = BigDecimal("281000"))

        whenever(assetConfigClient.find(cpfAsset.id)).thenReturn(
            PrivateAssetConfigDto(
                assetId = cpfAsset.id,
                policyType = "CPF",
                currency = "SGD",
                subAccounts =
                    listOf(
                        SubAccountDto(code = "OA", balance = BigDecimal("145000"), liquid = true),
                        SubAccountDto(code = "SA", balance = BigDecimal("78000"), liquid = true),
                        SubAccountDto(code = "MA", balance = BigDecimal("58000"), liquid = false)
                    )
            )
        )

        val data = allocationService.calculateAllocation(positions)

        // 145k OA + 78k SA = 223k liquid; 58k MA non-liquid.
        assertThat(data.compositeLiquid).isEqualByComparingTo("223000")
        assertThat(data.compositeNonLiquid).isEqualByComparingTo("58000")
        // Total unchanged — split is a refinement, not a re-count.
        assertThat(data.totalValue).isEqualByComparingTo("281000")
    }

    @Test
    fun `calculateAllocation reports a held tax wrapper apart from the composite split`() {
        val sgd = Currency("SGD")
        val portfolio = TestHelpers.createTestPortfolio(currencyCode = "SGD", baseCurrency = "SGD")

        val cpfAsset = TestHelpers.createTestAsset(code = "userA.CPF", marketCode = "PRIVATE")
        val cpf = Position(cpfAsset, portfolio)
        cpf.subAccounts["OA"] = BigDecimal("100000")
        cpf.subAccounts["MA"] = BigDecimal("50000")
        cpf.moneyValues[Position.In.PORTFOLIO] =
            MoneyValues(sgd).apply { marketValue = BigDecimal("150000") }

        val wrapperAsset = TestHelpers.createTestAsset(code = "userA.401K", marketCode = "PRIVATE")
        val wrapper = Position(wrapperAsset, portfolio)
        wrapper.subAccounts["PRE_TAX"] = BigDecimal("60000")
        wrapper.subAccounts["MATCH"] = BigDecimal("20000")
        wrapper.moneyValues[Position.In.PORTFOLIO] =
            MoneyValues(sgd).apply { marketValue = BigDecimal("108000") }

        val positions = TestHelpers.createTestPositions(portfolio, listOf(cpf, wrapper))
        positions.totals[Position.In.PORTFOLIO] =
            Totals(currency = sgd, marketValue = BigDecimal("258000"))

        whenever(assetConfigClient.find(cpfAsset.id)).thenReturn(
            PrivateAssetConfigDto(
                assetId = cpfAsset.id,
                policyType = "CPF",
                currency = "SGD",
                subAccounts =
                    listOf(
                        SubAccountDto(code = "OA", balance = BigDecimal("100000"), liquid = true),
                        SubAccountDto(code = "MA", balance = BigDecimal("50000"), liquid = false)
                    )
            )
        )
        whenever(assetConfigClient.find(wrapperAsset.id)).thenReturn(
            PrivateAssetConfigDto(
                assetId = wrapperAsset.id,
                policyType = "US_401K",
                currency = "USD",
                subAccounts =
                    listOf(
                        SubAccountDto(code = "PRE_TAX", balance = BigDecimal("60000"), liquid = true),
                        SubAccountDto(code = "MATCH", balance = BigDecimal("20000"), liquid = false)
                    )
            )
        )

        val data = allocationService.calculateAllocation(positions)

        // The composite split is CPF alone; the wrapper is reported at its
        // market value in the allocation's currency, whatever its flags.
        assertThat(data.compositeLiquid).isEqualByComparingTo("100000")
        assertThat(data.compositeNonLiquid).isEqualByComparingTo("50000")
        assertThat(data.heldWrapperValue).isEqualByComparingTo("108000")
        assertThat(data.totalValue).isEqualByComparingTo("258000")
    }

    @Test
    fun `calculateAllocation leaves a held generic pension out of the CPF split`() {
        val sgd = Currency("SGD")
        val portfolio = TestHelpers.createTestPortfolio(currencyCode = "SGD", baseCurrency = "SGD")
        val pensionAsset = TestHelpers.createTestAsset(code = "userA.PENSION", marketCode = "PRIVATE")
        val pension = Position(pensionAsset, portfolio)
        pension.subAccounts["MAIN"] = BigDecimal("70000")
        pension.moneyValues[Position.In.PORTFOLIO] =
            MoneyValues(sgd).apply { marketValue = BigDecimal("70000") }
        val positions = TestHelpers.createTestPositions(portfolio, listOf(pension))
        positions.totals[Position.In.PORTFOLIO] =
            Totals(currency = sgd, marketValue = BigDecimal("70000"))
        whenever(assetConfigClient.find(pensionAsset.id)).thenReturn(
            PrivateAssetConfigDto(
                assetId = pensionAsset.id,
                policyType = "GENERIC",
                currency = "SGD",
                subAccounts = listOf(SubAccountDto(code = "MAIN", balance = BigDecimal("70000"), liquid = false))
            )
        )

        val data = allocationService.calculateAllocation(positions)

        // Not CPF and not a wrapper: a plain holding, in neither composite share.
        assertThat(data.compositeLiquid).isEqualByComparingTo("0")
        assertThat(data.compositeNonLiquid).isEqualByComparingTo("0")
        assertThat(data.heldWrapperValue).isEqualByComparingTo("0")
        assertThat(data.totalValue).isEqualByComparingTo("70000")
    }

    @Test
    fun `calculateAllocation skips composite lookup when position has no subAccounts`() {
        val sgd = Currency("SGD")
        val portfolio = TestHelpers.createTestPortfolio(currencyCode = "SGD", baseCurrency = "SGD")
        val asset = TestHelpers.createTestAsset(code = "VOO", marketCode = "US")
        val position = Position(asset, portfolio)
        position.moneyValues[Position.In.PORTFOLIO] =
            MoneyValues(sgd).apply { marketValue = BigDecimal("10000") }

        val positions = TestHelpers.createTestPositions(portfolio, listOf(position))
        positions.totals[Position.In.PORTFOLIO] =
            Totals(currency = sgd, marketValue = BigDecimal("10000"))

        val data = allocationService.calculateAllocation(positions)

        assertThat(data.compositeLiquid).isEqualByComparingTo("0")
        assertThat(data.compositeNonLiquid).isEqualByComparingTo("0")
        verify(assetConfigClient, org.mockito.kotlin.never()).find(any())
    }

    private val nzd = Currency("NZD")
    private val nzdPortfolio = TestHelpers.createTestPortfolio(currencyCode = "NZD", baseCurrency = "NZD")

    /** Shares worth 1,000 beside a cash account that holds [cash]. */
    private fun sharesAnd(cash: String): Positions {
        val shares = TestHelpers.createTestAsset(code = "AAA", marketCode = "US")
        val account =
            TestHelpers.createTestAsset(code = "NZD", marketCode = "CASH").apply {
                assetCategory = AssetCategory(AssetCategory.CASH, "Cash")
            }
        val held =
            listOf(shares to BigDecimal("1000"), account to BigDecimal(cash)).map { (asset, value) ->
                Position(asset, nzdPortfolio).apply {
                    moneyValues[Position.In.PORTFOLIO] = MoneyValues(nzd).apply { marketValue = value }
                }
            }
        return TestHelpers.createTestPositions(nzdPortfolio, held).apply {
            totals[Position.In.PORTFOLIO] = Totals(nzd, marketValue = BigDecimal("1000") + BigDecimal(cash))
        }
    }

    @Test
    fun `should have no shares when an overdrawn account without a rate is left out`() {
        val positions = sharesAnd(cash = "0")
        val account = positions.positions.values.single { it.asset.code == "NZD" }
        account.moneyValues[Position.In.TRADE] = MoneyValues(nzd).apply { marketValue = BigDecimal("-200") }
        account.getMoneyValues(Position.In.PORTFOLIO).marketValue = null
        positions.totals[Position.In.PORTFOLIO] =
            Totals(nzd, marketValue = null, leftOut = listOf(LeftOut.of(account)))

        val data = allocationService.calculateAllocation(positions)

        assertThat(listOf(data.totalValue, data.cashAllocation, data.equityAllocation, data.housingAllocation))
            .containsOnlyNulls()
        assertThat(data.categoryBreakdown.values.map { it.percentage }).containsOnlyNulls()
        assertThat(data.categoryBreakdown.getValue(AssetCategory.REPORT_EQUITY).marketValue)
            .isEqualByComparingTo("1000")
        assertThat(data.leftOut).singleElement().matches { it.debt }
    }

    @Test
    fun `should count an overdrawn account against the rest, so the parts add up`() {
        val data = allocationService.calculateAllocation(sharesAnd(cash = "-200"))

        val shares = data.categoryBreakdown.getValue(AssetCategory.REPORT_EQUITY)
        val cash = data.categoryBreakdown.getValue(AssetCategory.REPORT_CASH)
        assertThat(data.totalValue).isEqualByComparingTo("800")
        assertThat(shares.percentage).isEqualByComparingTo("125")
        assertThat(cash.marketValue).isEqualByComparingTo("-200")
        assertThat(cash.percentage).isEqualByComparingTo("-25")
        assertThat(data.cashAllocation).isEqualByComparingTo("-25")
    }

    @Test
    fun `should not name an account stated at zero as held`() {
        val data = allocationService.calculateAllocation(sharesAnd(cash = "0"))

        assertThat(data.heldAssetIds).containsExactly("AAA")
    }

    @ParameterizedTest
    @ValueSource(strings = ["-1000", "-1500"])
    fun `should show values but no percentages when they add up to nothing or less`(overdrawn: String) {
        val data = allocationService.calculateAllocation(sharesAnd(overdrawn))

        assertThat(data.categoryBreakdown.values.map { it.marketValue?.toInt() })
            .containsExactlyInAnyOrder(1000, overdrawn.toInt())
        assertThat(data.categoryBreakdown.values.map { it.percentage }).containsOnlyNulls()
        assertThat(listOf(data.cashAllocation, data.equityAllocation, data.housingAllocation)).containsOnlyNulls()
        assertThat(data.heldAssetIds).hasSize(2)
    }

    @Test
    fun `should convert the parts of an allocation that adds up to nothing`() {
        val pair = IsoCurrencyPair("NZD", "SGD")
        whenever(tokenService.bearerToken).thenReturn("token")
        whenever(fxService.getRates(any(), any()))
            .thenReturn(FxResponse(FxPairResults(mapOf(pair to FxRate(nzd, Currency("SGD"), BigDecimal("0.8"))))))

        val data = allocationService.calculateAllocation(sharesAnd(cash = "-1000"))
        val converted = allocationService.convertCurrency(data, "SGD", fxService)

        assertThat(converted.categoryBreakdown.getValue(AssetCategory.REPORT_CASH).marketValue)
            .isEqualByComparingTo("-800")
    }

    @Test
    fun `convertCurrency FX-scales compositeLiquid and compositeNonLiquid`() {
        // Allocation originally USD; user requests SGD. The composite-split
        // fields must FX-scale along with totalValue / categoryBreakdown —
        // otherwise downstream displays a SGD-labelled response with USD-
        // magnitude composite numbers, surfacing a ~22% understatement of
        // the CPF buckets on Mary's wealth tile.
        val usdAllocation =
            AllocationData(
                totalValue = BigDecimal("288194.11"),
                currency = "USD",
                compositeLiquid = BigDecimal("173940.00"),
                compositeNonLiquid = BigDecimal("45240.00"),
                heldWrapperValue = BigDecimal("10000.00")
            )

        val pair = IsoCurrencyPair(from = "USD", to = "SGD")
        val rate = BigDecimal("1.2873")
        whenever(tokenService.bearerToken).thenReturn("bearer")
        whenever(fxService.getRates(any<FxRequest>(), eq("bearer"))).thenReturn(
            FxResponse(
                FxPairResults(rates = mapOf(pair to FxRate(from = Currency("USD"), to = Currency("SGD"), rate = rate)))
            )
        )

        val result = allocationService.convertCurrency(usdAllocation, "SGD", fxService, "2024-01-15")

        assertThat(result.currency).isEqualTo("SGD")
        assertThat(result.totalValue).isEqualByComparingTo(BigDecimal("370992.28"))
        assertThat(result.compositeLiquid).isEqualByComparingTo(BigDecimal("223912.96"))
        assertThat(result.compositeNonLiquid).isEqualByComparingTo(BigDecimal("58237.45"))
        assertThat(result.heldWrapperValue).isEqualByComparingTo(BigDecimal("12873.00"))
    }

    @Test
    fun `should not know an allocation in a currency that has no rate`() {
        whenever(tokenService.bearerToken).thenReturn("bearer")
        whenever(fxService.getRates(any<FxRequest>(), eq("bearer"))).thenReturn(FxResponse(FxPairResults()))
        val inUsd = AllocationData(totalValue = BigDecimal("1000"), currency = "USD", compositeLiquid = BigDecimal.ZERO)

        val inSgd = allocationService.convertCurrency(inUsd, "SGD", fxService, "2024-01-15")

        assertThat(inSgd.totalValue).isNull()
        assertThat(inSgd.compositeLiquid).isEqualByComparingTo("0")
    }
}