package com.beancounter.marketdata.portfolio

import com.beancounter.auth.MockAuthConfig
import com.beancounter.common.contracts.BrokerWithAccountsResponse
import com.beancounter.common.contracts.PortfolioResponse
import com.beancounter.common.contracts.PortfoliosRequest
import com.beancounter.common.input.BrokerInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.PORTFOLIO_ROOT
import com.beancounter.marketdata.utils.RegistrationUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/**
 * A portfolio's default broker is one of the caller's own active brokers, and is cleared when
 * that broker is deleted.
 */
@SpringMvcDbTest
internal class PortfolioDefaultBrokerTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    private fun user(): Jwt = RegistrationUtils.registerUser(mockMvc, mockAuthConfig.getUserToken(SystemUser()))

    private fun code() =
        "DB" +
            UUID
                .randomUUID()
                .toString()
                .take(8)
                .uppercase()

    private fun broker(
        token: Jwt,
        name: String = "Broker ${UUID.randomUUID()}"
    ): String =
        objectMapper
            .readValue(
                mockMvc
                    .perform(
                        post("/brokers")
                            .with(jwt().jwt(token))
                            .content(objectMapper.writeValueAsBytes(BrokerInput(name = name)))
                            .contentType(MediaType.APPLICATION_JSON)
                    ).andExpect(status().isCreated)
                    .andReturn()
                    .response.contentAsString,
                BrokerWithAccountsResponse::class.java
            ).data.id

    private fun deactivate(
        token: Jwt,
        brokerId: String,
        name: String
    ) {
        mockMvc
            .perform(
                patch("/brokers/{id}", brokerId)
                    .with(jwt().jwt(token))
                    .content(objectMapper.writeValueAsBytes(BrokerInput(name = name, active = false)))
                    .contentType(MediaType.APPLICATION_JSON)
            ).andExpect(status().isOk)
    }

    private fun update(
        token: Jwt,
        id: String,
        input: PortfolioInput
    ) = mockMvc.perform(
        patch("$PORTFOLIO_ROOT/{id}", id)
            .with(jwt().jwt(token))
            .content(objectMapper.writeValueAsBytes(input))
            .contentType(MediaType.APPLICATION_JSON)
    )

    @Test
    fun `should create a portfolio with the caller's own broker as its default`() {
        val token = user()
        val brokerId = broker(token)

        val created =
            BcMvcHelper
                .portfolioCreate(PortfolioInput(code(), defaultBrokerId = brokerId), mockMvc, token)
                .data
                .single()

        assertThat(created.defaultBrokerId).isEqualTo(brokerId)
        assertThat(BcMvcHelper.portfolioById(created.id, mockMvc, token).defaultBrokerId).isEqualTo(brokerId)
    }

    @Test
    fun `should refuse another user's broker and save nothing`() {
        val token = user()
        val othersBroker = broker(user())
        val code = code()

        mockMvc
            .perform(
                post(PORTFOLIO_ROOT)
                    .with(jwt().jwt(token))
                    .content(
                        objectMapper.writeValueAsBytes(
                            PortfoliosRequest(listOf(PortfolioInput(code, defaultBrokerId = othersBroker)))
                        )
                    ).contentType(MediaType.APPLICATION_JSON)
            ).andExpect(status().isBadRequest)

        assertThat(BcMvcHelper.portfolios(mockMvc, token)).noneMatch { it.code == code }
    }

    @Test
    fun `should refuse an unknown broker on update and keep the default`() {
        val token = user()
        val brokerId = broker(token)
        val code = code()
        val created =
            BcMvcHelper
                .portfolioCreate(PortfolioInput(code, defaultBrokerId = brokerId), mockMvc, token)
                .data
                .single()

        update(token, created.id, PortfolioInput(code, defaultBrokerId = "no-such-broker"))
            .andExpect(status().isBadRequest)

        assertThat(BcMvcHelper.portfolioById(created.id, mockMvc, token).defaultBrokerId).isEqualTo(brokerId)
    }

    @Test
    fun `should refuse an inactive broker`() {
        val token = user()
        val name = "Inactive ${UUID.randomUUID()}"
        val brokerId = broker(token, name)
        deactivate(token, brokerId, name)

        mockMvc
            .perform(
                post(PORTFOLIO_ROOT)
                    .with(jwt().jwt(token))
                    .content(
                        objectMapper.writeValueAsBytes(
                            PortfoliosRequest(listOf(PortfolioInput(code(), defaultBrokerId = brokerId)))
                        )
                    ).contentType(MediaType.APPLICATION_JSON)
            ).andExpect(status().isBadRequest)
    }

    @Test
    fun `should keep a default broker deactivated since when another field is saved`() {
        val token = user()
        val name = "Closed ${UUID.randomUUID()}"
        val brokerId = broker(token, name)
        val code = code()
        val created =
            BcMvcHelper
                .portfolioCreate(PortfolioInput(code, defaultBrokerId = brokerId), mockMvc, token)
                .data
                .single()
        deactivate(token, brokerId, name)

        update(token, created.id, PortfolioInput(code, name = "Renamed", defaultBrokerId = brokerId))
            .andExpect(status().isOk)

        val saved = BcMvcHelper.portfolioById(created.id, mockMvc, token)
        assertThat(saved.name).isEqualTo("Renamed")
        assertThat(saved.defaultBrokerId).isEqualTo(brokerId)
    }

    @Test
    fun `should clear the default when updated to null`() {
        val token = user()
        val code = code()
        val created =
            BcMvcHelper
                .portfolioCreate(PortfolioInput(code, defaultBrokerId = broker(token)), mockMvc, token)
                .data
                .single()

        val updated =
            objectMapper
                .readValue(
                    update(token, created.id, PortfolioInput(code))
                        .andExpect(status().isOk)
                        .andReturn()
                        .response.contentAsString,
                    PortfolioResponse::class.java
                ).data

        assertThat(updated.defaultBrokerId).isNull()
        assertThat(BcMvcHelper.portfolioById(created.id, mockMvc, token).defaultBrokerId).isNull()
    }

    @Test
    fun `should clear the default when its broker is deleted`() {
        val token = user()
        val brokerId = broker(token)
        val created =
            BcMvcHelper
                .portfolioCreate(PortfolioInput(code(), defaultBrokerId = brokerId), mockMvc, token)
                .data
                .single()

        mockMvc
            .perform(delete("/brokers/{id}", brokerId).with(jwt().jwt(token)))
            .andExpect(status().isNoContent)

        assertThat(BcMvcHelper.portfolioById(created.id, mockMvc, token).defaultBrokerId).isNull()
    }
}