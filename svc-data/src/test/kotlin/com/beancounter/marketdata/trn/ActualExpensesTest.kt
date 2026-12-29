package com.beancounter.marketdata.trn

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.input.TrustedTrnQuery
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfigRequest
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfigService
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.fx.FxRateService
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.TRNS_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Gains and returns are worked out from the transactions read here. Only an expense that has been
 * paid is one of them: a projected cost of the asset, a proposed expense or a later one is not.
 */
@SpringMvcDbTest
class ActualExpensesTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var figiProxy: FigiProxy

    @MockitoBean
    private lateinit var fxClientService: FxRateService

    @MockitoBean
    private lateinit var cacheInvalidationProducer: CacheInvalidationProducer

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUserService: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var configService: PrivateAssetConfigService

    @Autowired
    private lateinit var mockMvc: MockMvc

    private val today = LocalDate.of(2026, 3, 2)

    @Test
    fun `should count only expenses paid up to the date`() {
        whenever(fxClientService.getRates(any(), any())).thenReturn(FxResponse(FxPairResults()))
        val token = mockAuthConfig.login(SystemUser("expenses", "expenses@testing.com"), systemUserService)
        val helper = BcMvcHelper(mockMvc, token)
        val flat =
            assetService
                .handle(AssetRequest(mapOf("FLAT" to AssetInput.toRealEstate(USD, "FLAT", "A flat", "expenses"))))
                .data
                .getValue("FLAT")
        configService.saveConfig(
            flat.id,
            PrivateAssetConfigRequest(
                monthlyManagementFee = BigDecimal("150"),
                monthlyBodyCorporateFee = BigDecimal("200"),
                annualInsurance = BigDecimal("900"),
                autoGenerateTransactions = true
            )
        )
        val portfolio = helper.portfolio(PortfolioInput(code = "EXPENSES", base = "USD", currency = "USD"))
        assertThat(read(portfolio, token)).isEmpty()

        fun expense(
            amount: String,
            date: LocalDate,
            status: TrnStatus
        ) = TrnInput(
            callerRef = CallerRef("TEST", "expenses", amount),
            assetId = flat.id,
            trnType = TrnType.EXPENSE,
            quantity = BigDecimal.ZERO,
            tradeAmount = BigDecimal(amount),
            tradeCurrency = "USD",
            tradeDate = date,
            status = status
        )
        helper.postTrn(
            TrnRequest(
                portfolio.id,
                listOf(
                    expense("2000", today.minusDays(5), TrnStatus.SETTLED),
                    expense("300", today.minusDays(5), TrnStatus.PROPOSED),
                    expense("400", today.plusDays(1), TrnStatus.SETTLED)
                )
            )
        )

        listOf(read(portfolio, token), ofAsset(portfolio, flat.id, token)).forEach { amounts ->
            assertThat(amounts).singleElement().satisfies({
                assertThat(it).isEqualByComparingTo("2000")
            })
        }
    }

    /** The amounts of the transactions a position in one asset is made from. */
    private fun ofAsset(
        portfolio: Portfolio,
        assetId: String,
        token: Jwt
    ): List<BigDecimal> =
        amounts(
            post("$TRNS_ROOT/query")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(TrustedTrnQuery(portfolio, today, assetId))),
            token
        )

    /** The amounts of the transactions a valuation on [today] is made from. */
    private fun read(
        portfolio: Portfolio,
        token: Jwt
    ): List<BigDecimal> = amounts(get("$TRNS_ROOT/portfolio/${portfolio.id}?asAt=$today"), token)

    private fun amounts(
        request: MockHttpServletRequestBuilder,
        token: Jwt
    ): List<BigDecimal> {
        val body =
            mockMvc
                .perform(request.with(jwt().jwt(token)))
                .andReturn()
                .response.contentAsString
        return objectMapper
            .readValue(body, TrnResponse::class.java)
            .data.trns
            .map { it.tradeAmount }
    }
}