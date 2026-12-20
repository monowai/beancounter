package com.beancounter.marketdata.providers.figi

import com.beancounter.auth.AutoConfigureMockAuth
import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.AssetResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants
import com.beancounter.marketdata.Constants.Companion.MSFT
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.NYSE
import com.beancounter.marketdata.Constants.Companion.P_CODE
import com.beancounter.marketdata.Constants.Companion.P_NAME
import com.beancounter.marketdata.MarketDataBoot
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.assets.figi.FigiBackfillService
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.assets.figi.FigiResponse
import com.beancounter.marketdata.assets.figi.FigiSearch
import com.beancounter.marketdata.assets.search.AssetSearchService
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.utils.ASSET_ROOT
import com.beancounter.marketdata.utils.RegistrationUtils.registerUser
import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.github.tomakehurst.wiremock.junit5.WireMockExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.core.type.TypeReference
import java.io.File

private const val BRK_B = "BRK.B"

/**
 * Bloomberg OpenFigi via mocks.
 */
@SpringBootTest(classes = [MarketDataBoot::class])
@ActiveProfiles("h2db", "figi")
@Tag("wiremock")
@AutoConfigureMockAuth
class FigiAssetApiTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var figiProxy: FigiProxy

    @Autowired
    private lateinit var marketService: MarketService

    @Autowired
    private lateinit var enrichmentFactory: EnrichmentFactory

    @Autowired
    private lateinit var assetSearchService: AssetSearchService

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var context: WebApplicationContext

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @Autowired
    private lateinit var assetFinder: AssetFinder

    @Autowired
    private lateinit var figiBackfillService: FigiBackfillService

    @Test
    fun is_CommonStockFound() {
        val asset =
            figiProxy.find(
                marketService.getMarket(NASDAQ.code),
                MSFT.code
            )
        assertThat(asset)
            .isNotNull
            .hasFieldOrPropertyWithValue(
                P_NAME,
                "MICROSOFT CORP"
            ).hasFieldOrPropertyWithValue(
                "compositeFigi",
                "BBG000BPH459"
            )
    }

    @Test
    fun `should backfill compositeFigi without changing the asset's identity`() {
        val created =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, MSFT.code), MSFT.code))
                .data.values
                .first()
        assetRepository.save(assetFinder.find(created.id).also { it.compositeFigi = null })

        val result = figiBackfillService.backfill(limit = 100)

        val backfilled = assetFinder.find(created.id)
        assertThat(result.resolved).isGreaterThanOrEqualTo(1)
        assertThat(result.resolved + result.unresolved.size + result.skipped.size).isEqualTo(result.attempted)
        assertThat(backfilled.compositeFigi).isEqualTo("BBG000BPH459")
        assertThat(backfilled.name).isEqualTo(created.name)
        assertThat(backfilled.category).isEqualTo(created.category)
    }

    @Test
    fun `should not backfill an asset that already has a compositeFigi`() {
        val created =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, MSFT.code), MSFT.code))
                .data.values
                .first()
        assetRepository.save(assetFinder.find(created.id).also { it.compositeFigi = "BBGKEEPME001" })

        figiBackfillService.backfill(limit = 100)

        assertThat(assetFinder.find(created.id).compositeFigi).isEqualTo("BBGKEEPME001")
    }

    @Test
    fun `should move past assets before the after cursor`() {
        val created =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, MSFT.code), MSFT.code))
                .data.values
                .first()
        assetRepository.save(assetFinder.find(created.id).also { it.compositeFigi = null })

        val result = figiBackfillService.backfill(limit = 100, after = created.id)

        assertThat(result.unresolved).doesNotContain(created.id)
        assertThat(assetFinder.find(created.id).compositeFigi).isNull()
    }

    @Test
    fun `should stop at a provider failure and resume from it`() {
        val failing =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, "FIGIFAIL", "Failing"), "FIGIFAIL"))
                .data.values
                .first()
        wireMock.stubFor(
            WireMock
                .post(WireMock.urlEqualTo("/v3/mapping"))
                .withRequestBody(WireMock.containing("FIGIFAIL"))
                .atPriority(1)
                .willReturn(WireMock.aResponse().withStatus(500))
        )

        val result = figiBackfillService.backfill(limit = 200)

        assertThat(result.failed).isEqualTo(failing.id)
        assertThat(result.unresolved).doesNotContain(failing.id)
        assertThat(result.lastId == null || result.lastId!! < failing.id).isTrue()
    }

    @Test
    fun `should stop when OpenFIGI reports an error in the response body`() {
        val throttled =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, "FIGIERR", "Throttled"), "FIGIERR"))
                .data.values
                .first()
        wireMock.stubFor(
            WireMock
                .post(WireMock.urlEqualTo("/v3/mapping"))
                .withRequestBody(WireMock.containing("FIGIERR"))
                .atPriority(1)
                .willReturn(
                    WireMock
                        .aResponse()
                        .withStatus(200)
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody("[{\"error\": \"Too Many Requests\"}]")
                )
        )

        val result = figiBackfillService.backfill(limit = 200)

        assertThat(result.failed).isEqualTo(throttled.id)
        assertThat(result.unresolved).doesNotContain(throttled.id)
    }

    @Test
    fun `should fall back to the default enricher when OpenFIGI reports an error`() {
        wireMock.stubFor(
            WireMock
                .post(WireMock.urlEqualTo("/v3/mapping"))
                .withRequestBody(WireMock.containing("FIGIDEF"))
                .atPriority(1)
                .willReturn(
                    WireMock
                        .aResponse()
                        .withStatus(200)
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody("[{\"error\": \"Too Many Requests\"}]")
                )
        )

        val created =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, "FIGIDEF", "Default Name"), "FIGIDEF"))
                .data.values
                .first()

        assertThat(created.name).isEqualTo("Default Name")
        assertThat(created.compositeFigi).isNull()
    }

    @Test
    fun `should not overwrite a composite FIGI that is already set`() {
        val created =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, MSFT.code), MSFT.code))
                .data.values
                .first()
        assetRepository.save(assetFinder.find(created.id).also { it.compositeFigi = "BBGKEEPME001" })

        val updated = assetRepository.updateCompositeFigi(created.id, "BBGOTHER0001")

        assertThat(updated).isZero()
        assertThat(assetFinder.find(created.id).compositeFigi).isEqualTo("BBGKEEPME001")
    }

    @Test
    fun `should clamp an out-of-range backfill limit`() {
        assertThat(figiBackfillService.backfill(limit = -5).attempted).isLessThanOrEqualTo(1)
    }

    @Test
    fun `should forbid a user from running the FIGI backfill`() {
        val mockMvc =
            MockMvcBuilders
                .webAppContextSetup(context)
                .apply<DefaultMockMvcBuilder>(SecurityMockMvcConfigurers.springSecurity())
                .build()
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .post("$ASSET_ROOT/figi/backfill")
                    .with(
                        SecurityMockMvcRequestPostProcessors
                            .jwt()
                            .authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_USER))
                    )
            ).andExpect(MockMvcResultMatchers.status().isForbidden)
    }

    @Test
    fun `should let an admin run the FIGI backfill`() {
        val mockMvc =
            MockMvcBuilders
                .webAppContextSetup(context)
                .apply<DefaultMockMvcBuilder>(SecurityMockMvcConfigurers.springSecurity())
                .build()
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .post("$ASSET_ROOT/figi/backfill")
                    .param("limit", "5")
                    .with(
                        SecurityMockMvcRequestPostProcessors
                            .jwt()
                            .authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_ADMIN))
                    )
            ).andExpect(MockMvcResultMatchers.status().isOk)
            .andExpect(MockMvcResultMatchers.jsonPath("$.attempted").isNumber)
    }

    @Test
    fun is_AdrFound() {
        val asset =
            figiProxy.find(
                marketService.getMarket(NASDAQ.code),
                "BAIDU"
            )
        assertThat(asset)
            .isNotNull
            .hasFieldOrPropertyWithValue(
                P_NAME,
                "BAIDU INC - SPON ADR"
            ).isNotNull
    }

    @Test
    fun is_ReitFound() {
        val asset =
            figiProxy.find(
                marketService.getMarket(NYSE.code),
                "OHI"
            )
        assertThat(asset)
            .isNotNull
            .hasFieldOrPropertyWithValue(
                P_NAME,
                "OMEGA HEALTHCARE INVESTORS"
            ).isNotNull
    }

    @Test
    fun is_SearchReturnsReitsAndStocks() {
        // Stub the /v3/search endpoint with mixed security types
        val filterResponse =
            ClassPathResource("mock/figi/filter-mixed-response.json").file.readText()
        wireMock.stubFor(
            WireMock
                .post(WireMock.urlEqualTo("/v3/search"))
                .withHeader(
                    "X-OPENFIGI-APIKEY",
                    WireMock.matching("demoxx")
                ).willReturn(
                    WireMock
                        .aResponse()
                        .withHeader(
                            HttpHeaders.CONTENT_TYPE,
                            MediaType.APPLICATION_JSON_VALUE
                        ).withBody(filterResponse)
                        .withStatus(200)
                )
        )

        val results = assetSearchService.search("omega", "US")
        assertThat(results.data)
            .isNotEmpty
            .extracting("symbol")
            .contains("OHI", "MSFT")
        // Preferred Stock should be filtered out
        assertThat(results.data)
            .extracting("symbol")
            .doesNotContain("FAKE")
    }

    @Test
    fun is_GlobalFigiSearchReturnsMultiExchangeResults() {
        // Stub the /v3/search endpoint with results from multiple exchanges
        val filterResponse =
            ClassPathResource("mock/figi/filter-global-response.json").file.readText()
        wireMock.stubFor(
            WireMock
                .post(WireMock.urlEqualTo("/v3/search"))
                .withHeader(
                    "X-OPENFIGI-APIKEY",
                    WireMock.matching("demoxx")
                ).willReturn(
                    WireMock
                        .aResponse()
                        .withHeader(
                            HttpHeaders.CONTENT_TYPE,
                            MediaType.APPLICATION_JSON_VALUE
                        ).withBody(filterResponse)
                        .withStatus(200)
                )
        )

        val results = assetSearchService.search("vector", "FIGI")
        assertThat(results.data).isNotEmpty
        // Should contain results from different exchanges
        assertThat(results.data).extracting("symbol").contains("VCT", "MSFT")
        // Should map FIGI exchange codes to BC market codes
        val vct = results.data.first { it.symbol == "VCT" }
        assertThat(vct.market).isEqualTo("NZX")
        val msft = results.data.first { it.symbol == "MSFT" }
        assertThat(msft.market).isEqualTo("US")
    }

    @Test
    fun is_MutualFundFound() {
        val asset =
            figiProxy.find(
                marketService.getMarket(NYSE.code),
                "XLF"
            )
        assertThat(asset)
            .isNotNull
            .hasFieldOrPropertyWithValue(
                P_NAME,
                "FINANCIAL SELECT SECTOR SPDR"
            ) // Unknown to BC, but is known to FIGI
            .hasNoNullFieldsOrPropertiesExcept(
                "id",
                "priceSymbol",
                "systemUser",
                "reportCategory",
                "sector",
                "industry",
                "expectedReturnRate",
                "classificationCheckedAt",
                "institutionId",
                "valuedAt",
                "valuationOrder"
            ).isNotNull
    }

    @Test
    fun is_BrkBFound() {
        val mockMvc =
            MockMvcBuilders
                .webAppContextSetup(context)
                .apply<DefaultMockMvcBuilder>(SecurityMockMvcConfigurers.springSecurity())
                .build()

        // Authorise the caller to access the BC API
        val token = mockAuthConfig.getUserToken(Constants.systemUser)
        registerUser(
            mockMvc,
            token
        )
        val market = marketService.getMarket(NYSE.code)
        assertThat(market).isNotNull.hasFieldOrPropertyWithValue(
            "enricher",
            null
        )
        // System default enricher is found
        assertThat(enrichmentFactory.getEnricher(market)).isNotNull

        val mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get(
                            "$ASSET_ROOT/{market}/{code}",
                            NYSE.code,
                            BRK_B
                        ).with(SecurityMockMvcRequestPostProcessors.jwt().jwt(token))
                        .contentType(MediaType.APPLICATION_JSON)
                ).andExpect(MockMvcResultMatchers.status().isOk)
                .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
                .andReturn()
        val (data) =
            objectMapper
                .readValue(
                    mvcResult.response.contentAsString,
                    AssetResponse::class.java
                )
        assertThat(data)
            .isNotNull
            .hasFieldOrPropertyWithValue(
                P_CODE,
                BRK_B
            )
        // Name may vary based on which enricher processed the asset first (FIGI or Alpha)
        assertThat(data.name).isIn(
            "BERKSHIRE HATHAWAY INC-CL B",
            "Berkshire Hathaway Inc."
        )
    }

    @Test
    fun is_DefaultAssetName() {
        //
        val assetRequest =
            AssetRequest(
                AssetInput(
                    NASDAQ.code,
                    "ABC",
                    "My Default Name"
                ),
                "ZZZ"
            )
        val assetResponse = assetService.handle(assetRequest)
        assertThat(assetResponse).isNotNull
        assertThat(assetResponse.data)
            .hasSize(1)
            .containsKey(
                assetRequest.data
                    .iterator()
                    .next()
                    .key
            )

        val createdAsset =
            assetResponse.data
                .iterator()
                .next()
                .value
        assertThat(createdAsset)
            .hasFieldOrPropertyWithValue(
                P_NAME,
                createdAsset.name
            ).hasFieldOrPropertyWithValue(
                P_CODE,
                createdAsset.code
            )
    }

    @BeforeEach
    fun mockApis() {
        val prefix = "/mock/figi"

        mock(
            ClassPathResource("$prefix/common-stock-response.json").file,
            MSFT.code,
            "Common Stock"
        )

        mock(
            ClassPathResource("$prefix/adr-response.json").file,
            "BAIDU",
            "Depositary Receipt"
        )

        mock(
            ClassPathResource("$prefix/reit-response.json").file,
            "OHI",
            "REIT"
        )

        mock(
            ClassPathResource("$prefix/mf-response.json").file,
            "XLF",
            "REIT"
        )

        mock(
            ClassPathResource("$prefix/brkb-response.json").file,
            "BRK/B",
            "Common Stock"
        )
        wireMock.stubFor(
            WireMock
                .any(WireMock.anyUrl())
                .atPriority(10)
                .willReturn(
                    WireMock
                        .aResponse()
                        .withStatus(200)
                        .withHeader(
                            HttpHeaders.CONTENT_TYPE,
                            MediaType.APPLICATION_JSON_VALUE
                        ).withBody(
                            // OpenFIGI v3 signals a no-match with `warning`, not `error`.
                            "[{\"warning\": \"No identifier found.\"}]"
                        )
                )
        )
    }

    companion object {
        @JvmField
        @RegisterExtension
        val wireMock: WireMockExtension =
            WireMockExtension
                .newInstance()
                .options(WireMockConfiguration.options().dynamicPort())
                .configureStaticDsl(true)
                .build()

        @JvmStatic
        @org.springframework.test.context.DynamicPropertySource
        fun wireMockProps(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            registry.add("wiremock.server.port") { wireMock.port }
        }

        @JvmStatic
        fun mock(
            jsonFile: File,
            code: String,
            securityType: String
        ) {
            val search =
                FigiSearch(
                    idValue = code,
                    exchCode = "US",
                    securityType2 = securityType
                )
            val searchCollection: MutableCollection<FigiSearch> = ArrayList()
            searchCollection.add(search)
            val response: Collection<FigiResponse> =
                objectMapper.readValue(
                    jsonFile,
                    object : TypeReference<Collection<FigiResponse>>() {}
                )
            wireMock.stubFor(
                WireMock
                    .post(WireMock.urlEqualTo("/v3/mapping"))
                    .withRequestBody(
                        WireMock.equalToJson(objectMapper.writeValueAsString(searchCollection))
                    ).withHeader(
                        "X-OPENFIGI-APIKEY",
                        WireMock.matching("demoxx")
                    ).willReturn(
                        WireMock
                            .aResponse()
                            .withHeader(
                                HttpHeaders.CONTENT_TYPE,
                                MediaType.APPLICATION_JSON_VALUE
                            ).withBody(objectMapper.writeValueAsString(response))
                            .withStatus(200)
                    )
            )
        }
    }
}