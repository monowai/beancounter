package com.beancounter.marketdata.assets

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import com.beancounter.marketdata.utils.ASSET_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put

private const val CODE = "SAVINGS"
private const val NAME = "Private to its owner"

/** A signed-in user makes private assets for themselves only, and finds nobody else's by its code. */
@SpringMvcDbTest
internal class AssetOwnerTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private val owner = SystemUser(id = "asset-owner", email = "asset-owner@test.com")
    private val other = SystemUser(id = "asset-other", email = "asset-other@test.com")
    private val theirCode = "${owner.id}.$CODE"

    @BeforeEach
    fun `register both and give the owner an asset`() {
        mockAuthConfig.login(other, registration)
        mockAuthConfig.login(owner, registration)
        if (stored(theirCode) == null) {
            assertThat(create(owner, CODE, NAME).status).isEqualTo(200)
        }
    }

    private fun stored(code: String) =
        assetRepository.findByMarketCodeAndCode(PrivateMarketDataProvider.ID, code).orElse(null)

    private fun call(
        token: Jwt,
        request: MockHttpServletRequestBuilder,
        body: Any? = null
    ): MockHttpServletResponse {
        request.with(jwt().jwt(token)).with(csrf()).contentType(APPLICATION_JSON)
        body?.let { request.content(objectMapper.writeValueAsBytes(it)) }
        return mockMvc.perform(request).andReturn().response
    }

    private fun create(
        user: SystemUser,
        code: String,
        name: String,
        ownerId: String = ""
    ) = call(
        mockAuthConfig.getUserToken(user),
        post(ASSET_ROOT),
        AssetRequest(mapOf(code to AssetInput.toAccount(USD, code, name, ownerId)))
    )

    private fun read(request: MockHttpServletRequestBuilder) = call(mockAuthConfig.getUserToken(other), request)

    @Test
    fun `should refuse an asset made for another user`() {
        assertThat(create(other, "PLANTED", "Planted", owner.id).status).isEqualTo(403)

        assertThat(stored("${owner.id}.PLANTED")).isNull()
    }

    @Test
    fun `should make an asset for a user who names themselves`() {
        assertThat(create(other, "MINE", "Mine", other.id).status).isEqualTo(200)

        assertThat(stored("${other.id}.MINE")?.systemUser?.id).isEqualTo(other.id)
    }

    @Test
    fun `should not hand over another user's asset when one is made with its full code`() {
        val made = create(other, theirCode, "Mine")

        assertThat(made.contentAsString).doesNotContain(NAME)
        assertThat(stored(theirCode)?.name).isEqualTo(NAME)
    }

    @Test
    fun `should not find another user's asset by its full code`() {
        val asset = read(get("$ASSET_ROOT/PRIVATE/$theirCode"))

        assertThat(asset.status).isNotEqualTo(200)
        assertThat(asset.contentAsString).doesNotContain(NAME)
    }

    @Test
    fun `should not price another user's asset by its full code`() {
        val price = read(get("/prices/PRIVATE/$theirCode"))
        val prices =
            call(
                mockAuthConfig.getUserToken(other),
                post("/prices"),
                mapOf("assets" to listOf(mapOf("market" to "PRIVATE", "code" to theirCode)))
            )

        assertThat(price.contentAsString).doesNotContain(NAME)
        assertThat(prices.contentAsString).doesNotContain(NAME)
    }

    @Test
    fun `should find the caller's own asset by its full code`() {
        val asset = call(mockAuthConfig.getUserToken(owner), get("$ASSET_ROOT/PRIVATE/$theirCode"))

        assertThat(asset.status).isEqualTo(200)
        assertThat(asset.contentAsString).contains(NAME)
    }

    @Test
    fun `should not list other users' assets on the private market`() {
        create(other, "LISTED", "Listed")

        assertThat(read(get("$ASSET_ROOT/market/PRIVATE")).contentAsString)
            .contains("${other.id}.LISTED")
            .doesNotContain(NAME)
    }

    @Test
    fun `should not let a user enrich another user's asset`() {
        val theirs = stored(theirCode)!!

        val enriched = read(post("$ASSET_ROOT/${theirs.id}/enrich"))

        assertThat(enriched.status).isEqualTo(400)
        assertThat(stored(theirCode)?.name).isEqualTo(NAME)
        assertThat(stored(theirCode)?.systemUser?.id).isEqualTo(owner.id)
    }

    @Test
    fun `should not find another user's asset in a search without a market`() {
        create(other, "$CODE-2", "Mine")

        val found = read(get("$ASSET_ROOT/search?keyword=savings")).contentAsString

        assertThat(found).contains("Mine").doesNotContain(NAME)
    }

    @Test
    fun `should not let a user classify another user's asset`() {
        val theirs = stored(theirCode)!!
        val body = mapOf("sector" to "Planted")

        val byOther = call(mockAuthConfig.getUserToken(other), put("/classifications/${theirs.id}"), body)
        val byOwner = call(mockAuthConfig.getUserToken(owner), put("/classifications/${theirs.id}"), body)

        assertThat(byOther.status).isEqualTo(400)
        assertThat(byOwner.status).isEqualTo(200)
    }

    @Test
    fun `should not refresh the classification of another user's asset`() {
        read(post("/classifications/refresh/${stored(theirCode)!!.id}"))
        read(post("/classifications/refresh/PRIVATE/$theirCode"))

        assertThat(stored(theirCode)?.classificationCheckedAt).isNull()
    }

    @Test
    fun `should leave the caller's own asset as it is when it is enriched`() {
        val mine = stored(theirCode)!!

        val enriched = call(mockAuthConfig.getUserToken(owner), post("$ASSET_ROOT/${mine.id}/enrich"))

        assertThat(enriched.status).isEqualTo(200)
        assertThat(stored(theirCode)?.name).isEqualTo(NAME)
    }
}