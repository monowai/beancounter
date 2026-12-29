package com.beancounter.marketdata.assets

import com.beancounter.auth.MockAuthConfig
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.AssetResponse
import com.beancounter.common.contracts.AssetUpdateResponse
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Status
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.AssetUtils.Companion.getAssetInput
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.enrichment.DefaultEnricher
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.providers.alpha.AlphaGateway
import com.beancounter.marketdata.providers.alpha.AlphaMockUtils.ALPHA_MOCK
import com.beancounter.marketdata.utils.ASSET_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultHandlers
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.module.kotlin.readValue
import java.util.Locale

private const val ID = "id"

private const val NAME = "name"

@SpringMvcDbTest
internal class AssetControllerTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    /** The provider NASDAQ is priced by unless configured otherwise: no test may call the real one. */
    @MockitoBean
    private lateinit var alphaGateway: AlphaGateway

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    fun setup(
        enrichmentFactory: EnrichmentFactory,
        defaultEnricher: DefaultEnricher
    ) {
        enrichmentFactory.register(defaultEnricher)
    }

    @Test
    fun `create asset then find by id`() {
        val firstAsset =
            getTestAsset(
                market = NASDAQ,
                code = "MyCode"
            )
        val secondAsset =
            getTestAsset(
                market = NASDAQ,
                code = "Second"
            )
        val assetInputMap =
            mapOf(
                toKey(firstAsset) to
                    getAssetInput(
                        NASDAQ.code,
                        firstAsset.code
                    ),
                toKey(secondAsset) to
                    getAssetInput(
                        NASDAQ.code,
                        secondAsset.code
                    )
            )
        var mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post(ASSET_ROOT)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).content(objectMapper.writeValueAsString(AssetRequest(assetInputMap)))
                        .with(csrf())
                        .contentType(APPLICATION_JSON)
                ).andDo(MockMvcResultHandlers.print())
                .andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        val (data) = objectMapper.readValue<AssetUpdateResponse>(mvcResult.response.contentAsString)
        assertThat(data).hasSize(assetInputMap.size)
        isAssetValid(
            data[toKey(firstAsset)]!!,
            firstAsset
        )
        isAssetValid(
            data[toKey(secondAsset)]!!,
            secondAsset
        )

        val asset = data[toKey(secondAsset)]
        mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get(
                            "$ASSET_ROOT/{assetId}",
                            asset!!.id
                        ).with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        val (data1) =
            objectMapper.readValue(
                mvcResult.response.contentAsString,
                AssetResponse::class.java
            )
        assertThat(data1).isEqualTo(asset)

        mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get(
                            "$ASSET_ROOT/{marketCode}/{assetCode}",
                            asset.market.code,
                            asset.code
                        ).with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        assertThat(
            objectMapper
                .readValue(
                    mvcResult.response.contentAsString,
                    AssetResponse::class.java
                ).data
        ).isEqualTo(asset)
    }

    private fun isAssetValid(
        dataAsset: Asset,
        asset: Asset
    ) {
        assertThat(dataAsset)
            .isNotNull
            .hasFieldOrProperty(ID)
            .hasFieldOrProperty("market")
            .hasFieldOrPropertyWithValue(
                NAME,
                asset.name
            ).hasFieldOrPropertyWithValue(
                "code",
                asset.code.uppercase(Locale.getDefault())
            ).hasFieldOrPropertyWithValue(
                "marketCode",
                NASDAQ.code
            ).hasFieldOrPropertyWithValue(
                "version",
                "1"
            ).hasFieldOrPropertyWithValue(
                "status",
                Status.Active
            )
    }

    @Test
    fun `create same asset twice has same ID`() {
        var asset =
            AssetInput(
                NASDAQ.code,
                "MyCodeX",
                "\"quotes should be removed\"",
                null
            )
        var assetRequest = AssetRequest(mapOf(toKey(asset) to asset))
        var mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post(ASSET_ROOT)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).content(objectMapper.writeValueAsBytes(assetRequest))
                        .with(csrf())
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        var assetUpdateResponse =
            objectMapper.readValue<AssetUpdateResponse>(mvcResult.response.contentAsString)
        val createdAsset = assetUpdateResponse.data[toKey(asset)]
        assertThat(createdAsset)
            .isNotNull
            .hasFieldOrProperty(ID)
            .hasFieldOrPropertyWithValue(
                NAME,
                "quotes should be removed"
            ).hasFieldOrProperty("market")

        asset =
            AssetInput(
                NASDAQ.code,
                "MyCodeX",
                "Random Change",
                null
            )
        assetRequest = AssetRequest(mapOf(toKey(asset) to asset))
        mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post(ASSET_ROOT)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).with(csrf())
                        .content(objectMapper.writeValueAsBytes(assetRequest))
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        assetUpdateResponse =
            objectMapper.readValue<AssetUpdateResponse>(mvcResult.response.contentAsString)
        val updatedAsset = assetUpdateResponse.data[toKey(asset)]
        assertThat(updatedAsset).isEqualTo(createdAsset)
    }

    @Test
    fun `list INDEX market assets via market endpoint`() {
        val gspc =
            AssetInput(
                market = "INDEX",
                code = "GSPC",
                name = "S&P 500",
                category = AssetCategory.INDEX
            )
        val ftse =
            AssetInput(
                market = "INDEX",
                code = "FTSE",
                name = "FTSE 100",
                category = AssetCategory.INDEX
            )
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .post(ASSET_ROOT)
                    .with(
                        SecurityMockMvcRequestPostProcessors
                            .jwt()
                            .jwt(mockAuthConfig.getUserToken())
                    ).with(csrf())
                    .content(
                        objectMapper.writeValueAsBytes(
                            AssetRequest(mapOf(toKey(gspc) to gspc, toKey(ftse) to ftse))
                        )
                    ).contentType(APPLICATION_JSON)
            ).andExpect(status().isOk)

        val mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/market/{market}", "INDEX")
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        val response = objectMapper.readValue<AssetUpdateResponse>(mvcResult.response.contentAsString)
        assertThat(response.data.values.map { it.code })
            .contains("GSPC", "FTSE")
        assertThat(response.data.values).allMatch { it.marketCode == "INDEX" }
    }

    @Test
    fun `lookup index asset via URL with caret-prefix code`() {
        val input =
            AssetInput(
                market = "INDEX",
                code = "GSPC",
                name = "S&P 500",
                category = AssetCategory.INDEX
            )
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .post(ASSET_ROOT)
                    .with(
                        SecurityMockMvcRequestPostProcessors
                            .jwt()
                            .jwt(mockAuthConfig.getUserToken())
                    ).with(csrf())
                    .content(objectMapper.writeValueAsBytes(AssetRequest(mapOf(toKey(input) to input))))
                    .contentType(APPLICATION_JSON)
            ).andExpect(status().isOk)

        val mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/{marketCode}/{assetCode}", "INDEX", "GSPC")
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        val response = objectMapper.readValue<AssetResponse>(mvcResult.response.contentAsString)
        assertThat(response.data.code).isEqualTo("GSPC")
        assertThat(response.data.marketCode).isEqualTo("INDEX")
        assertThat(response.data.assetCategory.id).isEqualTo(AssetCategory.INDEX)
    }

    @Test
    fun `create market index asset with INDEX category`() {
        val input =
            AssetInput(
                market = "INDEX",
                code = "GSPC",
                name = "S&P 500",
                category = AssetCategory.INDEX
            )
        val assetRequest = AssetRequest(mapOf(toKey(input) to input))

        val mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post(ASSET_ROOT)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).with(csrf())
                        .content(objectMapper.writeValueAsBytes(assetRequest))
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        val response = objectMapper.readValue<AssetUpdateResponse>(mvcResult.response.contentAsString)
        val created = response.data[toKey(input)]
        assertThat(created)
            .isNotNull
            .hasFieldOrPropertyWithValue("code", "GSPC")
            .hasFieldOrPropertyWithValue("marketCode", "INDEX")
        assertThat(created!!.assetCategory.id).isEqualTo(AssetCategory.INDEX)
        assertThat(created.effectiveReportCategory).isEqualTo(AssetCategory.REPORT_INDEX)
    }

    @Test
    fun `get asset with includePrice returns price data`() {
        // First create an asset
        val asset =
            getTestAsset(
                market = NASDAQ,
                code = "PRICEASSET"
            )
        val assetInputMap =
            mapOf(
                toKey(asset) to
                    getAssetInput(
                        NASDAQ.code,
                        asset.code
                    )
            )
        val createResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post(ASSET_ROOT)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).content(objectMapper.writeValueAsString(AssetRequest(assetInputMap)))
                        .with(csrf())
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andReturn()

        val createdAsset =
            objectMapper
                .readValue<AssetUpdateResponse>(createResult.response.contentAsString)
                .data[toKey(asset)]!!

        // Fetch without includePrice - price should be null
        var mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/{assetId}", createdAsset.id)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andReturn()

        var response = objectMapper.readValue<AssetResponse>(mvcResult.response.contentAsString)
        assertThat(response.data.id).isEqualTo(createdAsset.id)
        assertThat(response.price).isNull()

        // Fetch with includePrice=false - price should be null
        mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/{assetId}", createdAsset.id)
                        .param("includePrice", "false")
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andReturn()

        response = objectMapper.readValue<AssetResponse>(mvcResult.response.contentAsString)
        assertThat(response.data.id).isEqualTo(createdAsset.id)
        assertThat(response.price).isNull()

        // Fetch with includePrice=true - the provider's price comes with it
        whenever(alphaGateway.getCurrent(any(), any()))
            .thenReturn(ClassPathResource("$ALPHA_MOCK/msft-global.json").getContentAsString(Charsets.UTF_8))
        mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/{assetId}", createdAsset.id)
                        .param("includePrice", "true")
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        )
                ).andExpect(status().isOk)
                .andReturn()

        response = objectMapper.readValue<AssetResponse>(mvcResult.response.contentAsString)
        assertThat(response.data.id).isEqualTo(createdAsset.id)
        assertThat(response.price?.close).isEqualByComparingTo("184.68")
    }

    @Test
    fun `missing asset throws appropriate error`() {
        // Invalid market code - throws NotFoundException (NOT_FOUND)
        var result =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/twee/blah")
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).with(csrf())
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isNotFound)
        assertThat(result.andReturn().resolvedException!!)
            .isNotNull
            .isInstanceOfAny(NotFoundException::class.java)

        // Valid market but missing asset - throws NotFoundException (NOT_FOUND)
        result =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("$ASSET_ROOT/MOCK/blah")
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).contentType(APPLICATION_JSON)
                ).andExpect(status().isNotFound)
        assertThat(result.andReturn().resolvedException!!)
            .isNotNull
            .isInstanceOfAny(NotFoundException::class.java)

        // Asset ID not found - throws NotFoundException (NOT_FOUND)
        result =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get(
                            "$ASSET_ROOT/{assetId}",
                            "doesn't exist"
                        ).with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).contentType(APPLICATION_JSON)
                ).andExpect(status().isNotFound)
        assertThat(result.andReturn().resolvedException!!)
            .isNotNull
            .isInstanceOfAny(NotFoundException::class.java)
    }

    @Test
    fun `admin can patch any asset category and name`() {
        // Create a public-market asset (not user-owned)
        val asset = getTestAsset(market = NASDAQ, code = "ADMINEDIT")
        val createMap = mapOf(toKey(asset) to getAssetInput(NASDAQ.code, asset.code))
        val createResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post(ASSET_ROOT)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).with(csrf())
                        .content(objectMapper.writeValueAsString(AssetRequest(createMap)))
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andReturn()
        val created =
            objectMapper
                .readValue<AssetUpdateResponse>(createResult.response.contentAsString)
                .data[toKey(asset)]!!

        val update =
            AssetInput(
                market = NASDAQ.code,
                code = asset.code,
                name = "Updated Admin Name",
                category = "ETF"
            )

        val mvcResult =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .patch("$ASSET_ROOT/admin/{assetId}", created.id)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).with(csrf())
                        .content(objectMapper.writeValueAsString(update))
                        .contentType(APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andExpect(content().contentType(APPLICATION_JSON))
                .andReturn()

        val response = objectMapper.readValue<AssetResponse>(mvcResult.response.contentAsString)
        assertThat(response.data.id).isEqualTo(created.id)
        assertThat(response.data.name).isEqualTo("Updated Admin Name")
        assertThat(response.data.assetCategory.id).isEqualTo("ETF")
    }

    @Test
    fun `non-admin cannot patch admin asset endpoint`() {
        val noRoles =
            mockAuthConfig.tokenUtils.getNoRolesToken(
                SystemUser(email = "noroles@testing.com")
            )

        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .patch("$ASSET_ROOT/admin/{assetId}", "any-id")
                    .with(
                        SecurityMockMvcRequestPostProcessors
                            .jwt()
                            .jwt(noRoles)
                    ).with(csrf())
                    .content(
                        objectMapper.writeValueAsString(
                            AssetInput(
                                market = NASDAQ.code,
                                code = "X",
                                category = "ETF"
                            )
                        )
                    ).contentType(APPLICATION_JSON)
            ).andExpect(status().isForbidden)
    }
}