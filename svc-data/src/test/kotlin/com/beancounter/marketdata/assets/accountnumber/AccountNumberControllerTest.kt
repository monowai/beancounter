package com.beancounter.marketdata.assets.accountnumber

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private const val NUMBERS = "/assets/account-numbers"
private const val NUMBER = "000-123456-7"

/** The bank's own number for a private account: its owner sets, reads and removes it, nobody else. */
@SpringMvcDbTest
internal class AccountNumberControllerTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var accountNumbers: AssetAccountNumberRepository

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private fun login(id: String): SystemUser {
        val user = SystemUser(id = id, email = "$id@test.com")
        mockAuthConfig.login(user, registration)
        return user
    }

    private fun account(
        owner: SystemUser,
        code: String
    ): Asset =
        assetService
            .handle(
                AssetRequest(
                    mapOf(
                        code to
                            AssetInput(
                                market = PrivateMarketDataProvider.ID,
                                code = code,
                                name = code,
                                currency = USD.code,
                                category = AssetCategory.ACCOUNT,
                                owner = owner.id
                            )
                    )
                )
            ).data
            .getValue(code)

    private fun save(
        user: SystemUser,
        asset: Asset,
        number: String
    ): ResultActions =
        mockMvc.perform(
            put("/assets/${asset.id}/account-number")
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
                .content("""{"accountNumber":"$number"}""")
                .contentType(APPLICATION_JSON)
        )

    private fun numbers(user: SystemUser): Map<String, String> =
        JsonPath.read(
            mockMvc
                .perform(get(NUMBERS).with(jwt().jwt(mockAuthConfig.getUserToken(user))))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString,
            "$.data"
        )

    @Test
    fun `should keep the number as printed and replace it`() {
        val user = login("number-keep")
        val account = account(user, "NUMBER-KEEP")
        assertThat(numbers(user)).isEmpty()

        save(user, account, " $NUMBER ").andExpect(status().isNoContent)
        assertThat(numbers(user)).containsExactlyEntriesOf(mapOf(account.id to NUMBER))

        save(user, account, "GB00 TEST 0000 0000").andExpect(status().isNoContent)
        assertThat(numbers(user)).containsExactlyEntriesOf(mapOf(account.id to "GB00 TEST 0000 0000"))
    }

    @Test
    fun `should take the number off when it is blank`() {
        val user = login("number-clear")
        val account = account(user, "NUMBER-CLEAR")
        save(user, account, NUMBER)

        save(user, account, " ").andExpect(status().isNoContent)

        assertThat(numbers(user)).isEmpty()
    }

    @Test
    fun `should take a blank for an account that has no number, and delete that account`() {
        val user = login("number-none")
        val account = account(user, "NUMBER-NONE")

        save(user, account, "").andExpect(status().isNoContent)
        mockMvc
            .perform(
                delete("/assets/me/${account.id}")
                    .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                    .with(csrf())
            ).andExpect(status().is2xxSuccessful)

        assertThat(numbers(user)).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["<b>123</b>", "XXXX*1234", "-", "00000000000000000000000000000000000000000"])
    fun `should refuse what is not an account number`(number: String) {
        val user = login("number-refused")
        val account = account(user, "NUMBER-REFUSED")

        save(user, account, number).andExpect(status().is4xxClientError)

        assertThat(numbers(user)).isEmpty()
    }

    @Test
    fun `should neither show nor change the number of another user's account`() {
        val owner = login("number-owner")
        val account = account(owner, "NUMBER-OWNED")
        save(owner, account, NUMBER)
        val other = login("number-other")

        assertThat(numbers(other)).isEmpty()
        save(other, account, "999-999999-9").andExpect(status().is4xxClientError)

        assertThat(accountNumbers.findById(account.id).get().accountNumber).isEqualTo(NUMBER)
    }

    @ParameterizedTest
    @ValueSource(strings = [AuthConstants.SCOPE_SYSTEM, "SCOPE_beancounter:widget"])
    fun `should return 403 to a service and to a widget`(scope: String) {
        val token = mockAuthConfig.getUserToken(login("number-scope"))
        val caller = jwt().jwt(token).authorities(SimpleGrantedAuthority(scope))

        mockMvc.perform(get(NUMBERS).with(caller)).andExpect(status().isForbidden)
    }

    @Test
    fun `should go with the account when it is deleted`() {
        val user = login("number-delete")
        val account = account(user, "NUMBER-DELETE")
        save(user, account, NUMBER)

        mockMvc
            .perform(
                delete("/assets/me/${account.id}")
                    .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                    .with(csrf())
            ).andExpect(status().is2xxSuccessful)

        assertThat(accountNumbers.existsById(account.id)).isFalse()
    }
}