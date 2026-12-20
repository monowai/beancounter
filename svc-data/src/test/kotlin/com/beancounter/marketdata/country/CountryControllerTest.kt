package com.beancounter.marketdata.country

import com.beancounter.auth.MockAuthConfig
import com.beancounter.common.contracts.UserPreferencesRequest
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.utils.RegistrationUtils.registerUser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * GET /countries: every country in picker order, the caller's own first.
 */
@SpringMvcDbTest
class CountryControllerTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Test
    fun `should list the stored country first and not repeat it`() {
        val token =
            user("countries-stored@testing.com", UserPreferencesRequest(countryCode = "sg", baseCurrencyCode = "NZD"))

        val countries = countries(token)

        assertThat(countries.first()).isEqualTo(Country("SG", "Singapore", "Asia", own = true, sortOrder = 4))
        assertThat(countries.count { it.code == "SG" }).isEqualTo(1)
        assertThat(countries.count { it.own }).isEqualTo(1)
    }

    @Test
    fun `should fall back to the base currency's country when none is stored`() {
        val token = user("countries-base@testing.com", UserPreferencesRequest(baseCurrencyCode = "NZD"))

        val countries = countries(token)

        assertThat(countries.first()).isEqualTo(Country("NZ", "New Zealand", "Oceania", own = true, sortOrder = 2))
        assertThat(countries.count { it.code == "NZ" }).isEqualTo(1)
    }

    @Test
    fun `should give no own entry when neither the preference nor the base currency names a country`() {
        val token = user("countries-none@testing.com", UserPreferencesRequest(baseCurrencyCode = "EUR"))

        val countries = countries(token)

        assertThat(countries.none { it.own }).isTrue()
        assertThat(countries.first().continent).isEqualTo("Africa")
    }

    @Test
    fun `should reject an unauthenticated caller`() {
        mockMvc
            .perform(get("/countries").contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isUnauthorized)
    }

    private fun user(
        email: String,
        preferences: UserPreferencesRequest
    ): Jwt {
        val token = mockAuthConfig.getUserToken(SystemUser(email = email, auth0 = "auth0|$email"))
        registerUser(mockMvc, token)
        mockMvc
            .perform(
                patch("/me")
                    .with(jwt().jwt(token))
                    .with(csrf())
                    .content(objectMapper.writeValueAsString(preferences))
                    .contentType(MediaType.APPLICATION_JSON)
            ).andExpect(status().isOk)
        return token
    }

    private fun countries(token: Jwt): List<Country> {
        val result =
            mockMvc
                .perform(get("/countries").with(jwt().jwt(token)))
                .andExpect(status().isOk)
                .andReturn()
        return objectMapper.readValue(result.response.contentAsByteArray, CountriesResponse::class.java).data
    }
}