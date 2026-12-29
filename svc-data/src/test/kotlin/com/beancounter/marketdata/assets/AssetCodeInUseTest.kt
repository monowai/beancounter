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
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

private const val CODE = "MAIN-SAVINGS"

/** A private asset the caller makes needs a code of its own; an import names the owner, and finds the one there is. */
@SpringMvcDbTest
internal class AssetCodeInUseTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private fun login(id: String): SystemUser {
        val user = SystemUser(id = id, email = "$id@test.com")
        mockAuthConfig.login(user, registration)
        return user
    }

    private fun request(
        name: String,
        code: String = CODE,
        owner: String = ""
    ) = AssetRequest(mapOf(code to AssetInput.toAccount(USD, code, name, owner)))

    private fun create(
        user: SystemUser,
        name: String,
        code: String = CODE
    ): MockHttpServletResponse =
        mockMvc
            .perform(
                post(ASSET_ROOT)
                    .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                    .with(csrf())
                    .content(objectMapper.writeValueAsBytes(request(name, code)))
                    .contentType(APPLICATION_JSON)
            ).andReturn()
            .response

    private fun nameOf(user: SystemUser) =
        assetRepository.findByMarketCodeAndCode(PrivateMarketDataProvider.ID, "${user.id}.$CODE").get().name

    @Test
    fun `should say that a private code is in use and leave its asset alone`() {
        val user = login("code-in-use")
        assertThat(create(user, "First").status).isEqualTo(200)

        val refused = create(user, "Second", CODE.lowercase())

        assertThat(refused.status).isEqualTo(409)
        assertThat(JsonPath.read<String>(refused.contentAsString, "$.detail"))
            .isEqualTo("You already have an asset with the code $CODE. Use another name or code.")
        assertThat(nameOf(user)).isEqualTo("First")
    }

    @Test
    fun `should let another user have the same code`() {
        assertThat(create(login("code-first-user"), "Theirs").status).isEqualTo(200)

        assertThat(create(login("code-second-user"), "Mine").status).isEqualTo(200)
    }

    @Test
    fun `should find the private asset there is when an import names its owner`() {
        val user = login("code-import")
        create(user, "First")

        val found = assetService.handle(request("Second", owner = user.id)).data.getValue(CODE)

        assertThat(found.name).isEqualTo("First")
    }
}