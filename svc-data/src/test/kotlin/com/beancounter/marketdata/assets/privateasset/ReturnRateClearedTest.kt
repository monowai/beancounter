package com.beancounter.marketdata.assets.privateasset

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** No return rate has a meaning of its own: a retirement plan then uses its average. So a stored one can be cleared. */
@SpringMvcDbTest
class ReturnRateClearedTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var cacheInvalidationProducer: CacheInvalidationProducer

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUserService: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var mockMvc: MockMvc

    private lateinit var token: Jwt
    private lateinit var policyId: String

    @BeforeEach
    fun configure() {
        val name = "rate${System.nanoTime().toString().takeLast(8)}"
        token = mockAuthConfig.login(SystemUser(name, "$name@testing.com"), systemUserService)
        policyId =
            assetService
                .handle(AssetRequest(mapOf(name to AssetInput.toPolicy(USD, name, "A pension", name))))
                .data
                .getValue(name)
                .id
    }

    /** The rate that [request] answers with, null when it has none. */
    private fun rate(
        request: MockHttpServletRequestBuilder,
        body: String
    ): Double? {
        val answer =
            mockMvc
                .perform(request.with(jwt().jwt(token)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful)
                .andReturn()
                .response
        val rate = objectMapper.readTree(answer.contentAsString)["data"]["expectedReturnRate"]
        return if (rate == null || rate.isNull) null else rate.asDouble()
    }

    @Test
    fun `should keep an asset's rate when an update leaves it out, and clear it when it is sent as null`() {
        val update = { field: String ->
            rate(patch("/assets/me/$policyId"), """{"market": "PRIVATE", "code": "", "name": "Mine"$field}""")
        }

        assertThat(update(""", "expectedReturnRate": 0""")).isEqualTo(0.0)
        assertThat(update(""", "expectedReturnRate": 0.04""")).isEqualTo(0.04)
        assertThat(update("")).isEqualTo(0.04)
        assertThat(update(""", "expectedReturnRate": null""")).isNull()
        assertThat(update("")).isNull()
    }

    @Test
    fun `should keep a policy's rate when a save leaves it out, and clear it when it is sent as null`() {
        val save = { body: String -> rate(post("/assets/config/$policyId"), body) }

        assertThat(save("""{"expectedReturnRate": 0.04}""")).isEqualTo(0.04)
        assertThat(save("""{"payoutAge": 65}""")).isEqualTo(0.04)
        assertThat(save("""{"payoutAge": null, "expectedReturnRate": null}""")).isNull()
        assertThat(save("""{"expectedReturnRate": 0}""")).isEqualTo(0.0)
    }

    @Test
    fun `should keep the rate a private asset is created with`() {
        val create = { code: String, field: String ->
            val input = """{"market": "PRIVATE", "code": "$code", "name": "Mine", "currency": "USD"$field}"""
            assetService
                .handle(AssetRequest(mapOf(code to objectMapper.readValue(input, AssetInput::class.java))))
                .data
                .getValue(code)
                .expectedReturnRate
        }

        assertThat(create("RATED", """, "category": "POLICY", "expectedReturnRate": 0.04""")).isEqualTo(0.04)
        assertThat(create("UNRATED", """, "category": "POLICY"""")).isNull()
    }

    @Test
    fun `should not ask to clear a rate that the sender did not set`() {
        val sent = objectMapper.writeValueAsString(AssetInput("PRIVATE", "PENSION"))

        assertThat(sent).doesNotContain("expectedReturnRate")
        assertThat(objectMapper.readValue(sent, AssetInput::class.java).expectedReturnRate).isNull()
    }
}