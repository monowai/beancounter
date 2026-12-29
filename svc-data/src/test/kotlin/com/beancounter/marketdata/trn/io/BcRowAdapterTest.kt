package com.beancounter.marketdata.trn.io

import com.beancounter.client.ingest.AssetIngestService
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.TrustedTrnImportRequest
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.CASH_MARKET
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.NZD
import com.beancounter.marketdata.Constants.Companion.PRIVATE
import com.beancounter.marketdata.Constants.Companion.PRIVATE_MARKET
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.Constants.Companion.nzdCashBalance
import com.beancounter.marketdata.Constants.Companion.usdCashBalance
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.broker.BrokerSettlementAccountRepository
import com.beancounter.marketdata.currency.CurrencyService
import com.beancounter.marketdata.trn.CashTrnServices
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito.lenient
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/**
 * BC Row Adapter tests for handling various assertions around transformations.
 */
@ExtendWith(MockitoExtension::class)
class BcRowAdapterTest {
    companion object {
        const val BATCH_USX = "USX"
        const val CALLER_ID = "Kt-1jW3x1g"
        const val ASSET_NAME = "Caredx"
        const val TRADE_DATE = "2021-08-11"
    }

    @Mock
    private lateinit var assetFinder: AssetFinder

    @Mock
    private lateinit var currencyService: CurrencyService

    @Mock
    private lateinit var assetService: AssetService

    @Mock
    private lateinit var ais: AssetIngestService

    @Mock
    private lateinit var brokerSettlementAccountRepository: BrokerSettlementAccountRepository

    private lateinit var bcRowAdapter: BcRowAdapter
    private lateinit var cashTrnServices: CashTrnServices

    private val assetCode = "CDNA"
    private val csv = "CSV"
    private val portfolio: Portfolio = Portfolio(csv)
    private val asset = Asset(code = assetCode, market = NASDAQ)

    @BeforeEach
    fun setUp() {
        cashTrnServices =
            CashTrnServices(assetFinder, assetService, currencyService, brokerSettlementAccountRepository, mock())
        bcRowAdapter = BcRowAdapter(ais, cashTrnServices)

        setupMocks()
    }

    private fun setupMocks() {
        lenient()
            .`when`(
                ais.resolveAsset(
                    AssetInput(
                        NASDAQ.code,
                        assetCode,
                        ASSET_NAME,
                        owner = portfolio.owner.id
                    )
                )
            ).thenReturn(asset)

        lenient()
            .`when`(
                ais.resolveAsset(
                    AssetInput(
                        CASH_MARKET.code,
                        NZD.code,
                        name = "",
                        owner = portfolio.owner.id
                    )
                )
            ).thenReturn(nzdCashBalance)

        lenient()
            .`when`(
                ais.resolveAsset(
                    AssetInput(
                        CASH_MARKET.code,
                        USD.code,
                        "",
                        owner = portfolio.owner.id
                    )
                )
            ).thenReturn(usdCashBalance)

        lenient()
            .`when`(
                assetService.findOrCreate(
                    AssetInput(
                        CASH_MARKET.code,
                        NZD.code
                    )
                )
            ).thenReturn(nzdCashBalance)

        lenient()
            .`when`(
                assetService.findOrCreate(
                    AssetInput(
                        CASH_MARKET.code,
                        USD.code
                    )
                )
            ).thenReturn(usdCashBalance)

        lenient()
            .`when`(assetService.find(USD.code))
            .thenReturn(usdCashBalance)

        lenient()
            .`when`(assetService.find(NZD.code))
            .thenReturn(nzdCashBalance)
    }

    @Test
    fun `should handle trimmed CSV input values`() {
        val values =
            listOf(
                BATCH_USX,
                CALLER_ID,
                "BUY",
                NASDAQ.code,
                assetCode,
                ASSET_NAME,
                USD.code,
                USD.code,
                TRADE_DATE,
                "200.000000",
                "1.000000",
                USD.code,
                "77.780000",
                "0.00",
                "1.386674",
                "2000.00",
                "-2000.00",
                ""
            )

        // BC will receive data in the same manner
        val trustedTrnImportRequest = trustedTrnImportRequest(values)

        val result = bcRowAdapter.transform(trustedTrnImportRequest)
        // Transformation should still resolve without extra spaces.
        assertThat(result).isNotNull()
        assertThat(result.assetId).isEqualTo(asset.id)
        assertThat(result.trnType).isEqualTo(TrnType.BUY)
    }

    @Test
    fun `should handle missing asset gracefully`() {
        val values =
            listOf(
                BATCH_USX,
                CALLER_ID,
                "BUY",
                NASDAQ.code,
                "INVALID",
                ASSET_NAME,
                USD.code,
                USD.code,
                TRADE_DATE,
                "200.000000",
                "1.000000",
                USD.code,
                "77.780000",
                "0.00",
                "1.386674",
                "2000.00",
                "-2000.00",
                ""
            )

        // Mock the AssetIngestService to throw BusinessException for invalid asset
        lenient()
            .`when`(
                ais.resolveAsset(
                    AssetInput(
                        NASDAQ.code,
                        "INVALID",
                        ASSET_NAME,
                        owner = portfolio.owner.id
                    )
                )
            ).thenThrow(BusinessException("Asset not found"))

        val trustedTrnImportRequest = trustedTrnImportRequest(values)

        assertThrows(BusinessException::class.java) {
            bcRowAdapter.transform(trustedTrnImportRequest)
        }
    }

    @Test
    fun `should validate trade date format`() {
        val values =
            listOf(
                BATCH_USX,
                CALLER_ID,
                "BUY",
                NASDAQ.code,
                assetCode,
                ASSET_NAME,
                USD.code,
                USD.code,
                "invalid-date",
                "200.000000",
                "1.000000",
                USD.code,
                "77.780000",
                "0.00",
                "1.386674",
                "2000.00",
                "-2000.00",
                ""
            )

        val trustedTrnImportRequest = trustedTrnImportRequest(values)

        assertThrows(BusinessException::class.java) {
            bcRowAdapter.transform(trustedTrnImportRequest)
        }
    }

    @Test
    fun `should handle different transaction types`() {
        val values =
            listOf(
                BATCH_USX,
                CALLER_ID,
                "SELL",
                NASDAQ.code,
                assetCode,
                ASSET_NAME,
                USD.code,
                USD.code,
                TRADE_DATE,
                "200.000000",
                "1.000000",
                USD.code,
                "77.780000",
                "0.00",
                "1.386674",
                "2000.00",
                "-2000.00",
                ""
            )

        val trustedTrnImportRequest = trustedTrnImportRequest(values)

        val result = bcRowAdapter.transform(trustedTrnImportRequest)
        assertThat(result).isNotNull()
        assertThat(result.trnType).isEqualTo(TrnType.SELL)
    }

    @Test
    fun `INCOME on private account should settle to same account`() {
        val privateMarket = PRIVATE_MARKET
        val privateCash =
            Asset(
                code = "e2e-test.SGD-SAVINGS",
                id = "sgd-savings-id",
                name = "SGD Savings Account",
                market = privateMarket,
                category = AssetCategory.ACCOUNT,
                assetCategory = AssetCategory(AssetCategory.ACCOUNT, "Account")
            )

        lenient()
            .`when`(
                ais.resolveAsset(
                    AssetInput(
                        PRIVATE,
                        "SGD-SAVINGS",
                        name = "",
                        owner = portfolio.owner.id
                    )
                )
            ).thenReturn(privateCash)

        // CSV: INCOME on PRIVATE asset, empty CashAccount
        val values =
            listOf(
                "20250115", // Batch
                "", // CallerId
                "INCOME", // Type
                PRIVATE, // Market
                "SGD-SAVINGS", // Code
                "", // Name
                "", // CashAccount (empty — should auto-resolve to asset)
                "SGD", // CashCurrency
                "2025-01-15", // Date
                "1", // Quantity
                "", // BaseRate
                "SGD", // TradeCurrency
                "150", // Price
                "0", // Fees
                "", // PortfolioRate
                "", // TradeAmount
                "150", // CashAmount
                "Interest" // Comments
            )

        val result = bcRowAdapter.transform(trustedTrnImportRequest(values))

        assertThat(result.trnType).isEqualTo(TrnType.INCOME)
        // Cash should settle to the private account itself, not a generic SGD Balance
        assertThat(result.cashAssetId).isEqualTo(privateCash.id)
    }

    @Test
    fun `generic-cash FX_BUY settles to the sell currency, not the bought currency`() {
        // Buying USD by selling NZD from a generic cash balance: no specific bank
        // account is picked, so CashAccount is empty and the sell currency (NZD)
        // is carried in the CashCurrency column. The cash/settlement leg must debit
        // NZD — NOT self-settle to the bought USD asset.
        val values =
            listOf(
                "20250115", // Batch
                "", // CallerId
                "FX_BUY", // Type
                CASH_MARKET.code, // Market (buy side)
                USD.code, // Code (bought currency)
                "", // Name
                "", // CashAccount (empty — generic cash, no bank account)
                NZD.code, // CashCurrency (sell side)
                "2025-01-15", // Date
                "100", // Quantity (USD bought)
                "", // BaseRate
                USD.code, // TradeCurrency (buy currency)
                "1", // Price
                "0", // Fees
                "", // PortfolioRate
                "", // TradeAmount
                "-130", // CashAmount (NZD sold)
                "Buy USD/Sell NZD" // Comments
            )

        val result = bcRowAdapter.transform(trustedTrnImportRequest(values))

        assertThat(result.trnType).isEqualTo(TrnType.FX_BUY)
        // Cash leg must resolve the sell currency (NZD), not self-settle to USD.
        assertThat(result.cashAssetId).isEqualTo(nzdCashBalance.id)
    }

    // The browser sends its own date; an exchange settles on its own clock. A trade
    // dated today on its market is accepted whatever the service or JVM zone says.
    @Test
    fun `accepts a settled trade dated today on its market`() {
        val marketToday = LocalDate.now(ZoneId.of(asset.market.timezoneId))

        val result = bcRowAdapter.transform(trustedTrnImportRequest(buyRow(marketToday.toString())))

        assertThat(result.tradeDate).isEqualTo(marketToday)
    }

    @Test
    fun `rejects a settled trade dated after today on its market`() {
        val marketTomorrow = LocalDate.now(ZoneId.of(asset.market.timezoneId)).plusDays(1)

        assertThrows(BusinessException::class.java) {
            bcRowAdapter.transform(trustedTrnImportRequest(buyRow(marketTomorrow.toString())))
        }
    }

    // A proposed trade is a plan: it may be dated for when the order goes in.
    @Test
    fun `accepts a proposed trade dated weeks ahead`() {
        val planned = LocalDate.now(DateUtils.EARLIEST_ZONE).plusWeeks(3)

        val result =
            bcRowAdapter.transform(trustedTrnImportRequest(buyRow(planned.toString()) + "PROPOSED"))

        assertThat(result.tradeDate).isEqualTo(planned)
        assertThat(result.status).isEqualTo(TrnStatus.PROPOSED)
    }

    @Test
    fun `reads the cost date from its trailing column`() {
        val tradeDate = LocalDate.now(DateUtils().zoneId).minusDays(1)
        val row = buyRow(tradeDate.toString()) + listOf("SETTLED", "", "", "2016-11-18")

        val result = bcRowAdapter.transform(trustedTrnImportRequest(row))

        assertThat(result.costDate).isEqualTo(LocalDate.of(2016, 11, 18))
    }

    @Test
    fun `a row without the cost date column has none`() {
        val tradeDate = LocalDate.now(DateUtils().zoneId).minusDays(1)

        val result = bcRowAdapter.transform(trustedTrnImportRequest(buyRow(tradeDate.toString())))

        assertThat(result.costDate).isNull()
    }

    @Test
    fun `reads the tax from its trailing column`() {
        val tradeDate = LocalDate.now(DateUtils().zoneId).minusDays(1)
        val row = buyRow(tradeDate.toString()) + listOf("SETTLED", "", "", "", "7.50")

        val result = bcRowAdapter.transform(trustedTrnImportRequest(row))

        assertThat(result.tax).isEqualByComparingTo(BigDecimal("7.50"))
    }

    @Test
    fun `a row without the tax column has no tax`() {
        val tradeDate = LocalDate.now(DateUtils().zoneId).minusDays(1)

        val result = bcRowAdapter.transform(trustedTrnImportRequest(buyRow(tradeDate.toString())))

        assertThat(result.tax).isEqualByComparingTo(BigDecimal.ZERO)
    }

    private fun buyRow(tradeDate: String): List<String> =
        listOf(
            BATCH_USX,
            CALLER_ID,
            "BUY",
            NASDAQ.code,
            assetCode,
            ASSET_NAME,
            USD.code,
            USD.code,
            tradeDate,
            "200.000000",
            "1.000000",
            USD.code,
            "77.780000",
            "0.00",
            "1.386674",
            "2000.00",
            "-2000.00",
            ""
        )

    private fun trustedTrnImportRequest(values: List<String>): TrustedTrnImportRequest =
        TrustedTrnImportRequest(
            portfolio = portfolio,
            row = values
        )
}