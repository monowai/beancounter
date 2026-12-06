package com.beancounter.marketdata.trn.io

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.ImportFormat
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrustedTrnImportRequest
import com.beancounter.marketdata.Constants
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.Constants.Companion.msftInput
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.enrichment.DefaultEnricher
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.RegistrationUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal

/**
 * An imported row carries its tax in the trailing Tax column, and when the row
 * leaves TradeAmount blank, proceeds are stored net of tax and fees.
 */
@SpringMvcDbTest
class TrnCsvTaxTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var figiProxy: FigiProxy

    @MockitoBean
    private lateinit var fxTransactions: FxTransactions

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var trnImportService: TrnImportService

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var enrichmentFactory: EnrichmentFactory

    @Autowired
    private lateinit var defaultEnricher: DefaultEnricher

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    private lateinit var bcMvcHelper: BcMvcHelper

    @BeforeEach
    fun configure() {
        enrichmentFactory.register(defaultEnricher)
        val token = mockAuthConfig.getUserToken(Constants.systemUser)
        bcMvcHelper = BcMvcHelper(mockMvc, token)
        RegistrationUtils.registerUser(mockMvc, token)
        bcMvcHelper.asset(AssetRequest(msftInput))
    }

    private fun row(
        callerId: String,
        type: String,
        quantity: String,
        price: String,
        fees: String,
        tax: String
    ): List<String> =
        listOf(
            "20240212",
            callerId,
            type,
            "US",
            "MSFT",
            "",
            "",
            "USD",
            "2024-02-12",
            quantity,
            "",
            "USD",
            price,
            fees,
            "",
            "",
            "",
            "",
            "SETTLED",
            "",
            "",
            "",
            tax
        )

    private fun import(
        code: String,
        row: List<String>
    ) = trnImportService
        .fromCsvImport(
            TrustedTrnImportRequest(
                bcMvcHelper.portfolio(PortfolioInput(code, code, currency = USD.code)),
                ImportFormat.BC,
                row = row
            )
        ).single()

    @Test
    fun `should store a dividend's tax and its amount net of tax and fees`() {
        val imported = import("DIVITAX", row("D-1", "DIVI", "100", "0.50", "1.00", "7.50"))

        val stored = trnRepository.findById(imported.id).orElseThrow()
        assertThat(stored.tax).isEqualByComparingTo(BigDecimal("7.50"))
        assertThat(stored.tradeAmount).isEqualByComparingTo(BigDecimal("41.50"))
    }

    @Test
    fun `should store a sale's proceeds net of tax and fees`() {
        val imported = import("SELLTAX", row("S-1", "SELL", "10", "20", "3", "2"))

        val stored = trnRepository.findById(imported.id).orElseThrow()
        assertThat(stored.tax).isEqualByComparingTo(BigDecimal("2"))
        assertThat(stored.tradeAmount).isEqualByComparingTo(BigDecimal("195"))
    }
}