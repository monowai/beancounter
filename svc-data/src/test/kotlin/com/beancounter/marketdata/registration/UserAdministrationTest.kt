package com.beancounter.marketdata.registration

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.utils.RegistrationUtils.registerUser
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * What an administrator sees and does to a user: whether their email address is
 * confirmed, the stored administrator role, and offboarding their account.
 */
@SpringMvcDbTest
class UserAdministrationTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUsers: SystemUserRepository

    @Autowired
    private lateinit var roles: SystemUserRoleRepository

    @Autowired
    private lateinit var portfolioService: PortfolioService

    @Autowired
    private lateinit var portfolios: PortfolioRepository

    private lateinit var administrator: SystemUser

    @BeforeEach
    fun registerAdministrator() {
        roles.deleteAll()
        administrator = registered("administrator")
    }

    private fun signIn(
        name: String,
        vararg scopes: String
    ): Jwt =
        mockAuthConfig.tokenUtils.getUserToken(
            SystemUser(id = name, email = "$name@testing.com"),
            "auth0|$name",
            (listOf(AuthConstants.APP_NAME, AuthConstants.USER) + scopes).joinToString(" ")
        )

    private fun registered(name: String): SystemUser {
        registerUser(mockMvc, signIn(name))
        return systemUsers.findByEmail("$name@testing.com").orElseThrow()
    }

    private fun confirmed(name: String): SystemUser {
        val user = registered(name)
        me(signIn(name, AuthConstants.VERIFIED))
        return user
    }

    private fun me(token: Jwt) {
        mockMvc.perform(get("/me").with(jwt().jwt(token))).andExpect(status().isOk)
    }

    private fun asAdmin(request: MockHttpServletRequestBuilder): ResultActions =
        mockMvc.perform(
            request
                .with(
                    jwt()
                        .jwt(signIn("administrator"))
                        .authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_ADMIN))
                ).with(csrf())
        )

    private fun expectListed(
        user: SystemUser,
        field: String,
        value: Any?
    ) {
        val matcher = if (value == null) contains(nullValue()) else contains(value)
        asAdmin(get("/admin/users"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data[?(@.id == '${user.id}')].$field", matcher))
    }

    @Test
    fun `the list should say whether a user's email address is confirmed`() {
        val unseen = registered("confirm-unseen")
        val confirmed = confirmed("confirm-yes")
        val unconfirmed = registered("confirm-no")
        me(signIn("confirm-no"))

        expectListed(unseen, "emailConfirmed", null)
        expectListed(confirmed, "emailConfirmed", true)
        expectListed(unconfirmed, "emailConfirmed", false)
    }

    @Test
    fun `confirming an email address should show at once and outlast an unconfirmed login`() {
        val user = registered("confirm-later")
        me(signIn("confirm-later"))
        expectListed(user, "emailConfirmed", false)

        me(signIn("confirm-later", AuthConstants.VERIFIED))
        expectListed(user, "emailConfirmed", true)

        me(signIn("confirm-later"))
        expectListed(user, "emailConfirmed", true)
    }

    @Test
    fun `an API key without the confirmed scope should not mark the address unconfirmed`() {
        val user = registered("confirm-key")
        me(mockAuthConfig.tokenUtils.getUserOnlyToken(user))

        expectListed(user, "emailConfirmed", null)
    }

    @Test
    fun `an administrator should store and remove the administrator role`() {
        val user = confirmed("role-user")
        val other = confirmed("role-other")
        asAdmin(put("/admin/users/${other.id}/admin")).andExpect(status().isNoContent)

        asAdmin(put("/admin/users/${user.id}/admin")).andExpect(status().isNoContent)
        asAdmin(put("/admin/users/${user.id}/admin")).andExpect(status().isNoContent)

        expectListed(user, "admin", true)
        assertThat(roles.findAll().filter { it.systemUserId == user.id }.map { it.role to it.grantedBy })
            .containsExactly(SystemRole.ADMIN to administrator.id)

        asAdmin(delete("/admin/users/${user.id}/admin")).andExpect(status().isNoContent)
        expectListed(user, "admin", false)
    }

    @Test
    fun `a user without a confirmed email address should not become an administrator`() {
        val user = registered("role-unconfirmed")
        me(signIn("role-unconfirmed"))

        asAdmin(put("/admin/users/${user.id}/admin"))
            .andExpect(status().isBadRequest)
            .andExpect(content().string(containsString("confirmed email")))

        assertThat(roles.findAll().filter { it.systemUserId == user.id }).isEmpty()
    }

    @Test
    fun `the last administrator should keep the role`() {
        val user = confirmed("role-last")
        asAdmin(put("/admin/users/${user.id}/admin")).andExpect(status().isNoContent)

        asAdmin(delete("/admin/users/${user.id}/admin")).andExpect(status().isBadRequest)

        assertThat(roles.findAll().filter { it.systemUserId == user.id }).hasSize(1)
    }

    private fun ownsPortfolio(
        user: SystemUser,
        name: String,
        code: String
    ) {
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(signIn(name))
        portfolioService.save(listOf(PortfolioInput(code = code, name = code, currency = USD.code)))
        SecurityContextHolder.clearContext()
        assertThat(portfolios.findByOwner(user)).hasSize(1)
    }

    @Test
    fun `offboarding should erase and deactivate only the user named`() {
        val leaver = registered("leave-user")
        val stayer = registered("leave-stayer")
        ownsPortfolio(leaver, "leave-user", "LEAVER")
        ownsPortfolio(stayer, "leave-stayer", "STAYER")

        asAdmin(get("/admin/users/${leaver.id}/offboarding"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.summary.portfolioCount").value(1))
            .andExpect(jsonPath("$.data.ownerIds", contains(leaver.id, "auth0|leave-user")))
        asAdmin(delete("/admin/users/${leaver.id}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))

        assertThat(portfolios.findByOwner(leaver)).isEmpty()
        assertThat(systemUsers.findById(leaver.id).get().active).isFalse()
        assertThat(portfolios.findByOwner(stayer)).hasSize(1)
        assertThat(systemUsers.findById(stayer.id).get().active).isTrue()
    }

    @Test
    fun `an administrator should not offboard themselves or another administrator`() {
        val other = confirmed("leave-admin")
        asAdmin(put("/admin/users/${other.id}/admin")).andExpect(status().isNoContent)

        listOf(administrator, other).forEach { user ->
            asAdmin(get("/admin/users/${user.id}/offboarding")).andExpect(status().isBadRequest)
            asAdmin(delete("/admin/users/${user.id}")).andExpect(status().isBadRequest)
            assertThat(systemUsers.findById(user.id).get().active).isTrue()
        }
    }

    @Test
    fun `closing one's own account should give up the administrator role`() {
        val user = confirmed("leave-self")
        asAdmin(put("/admin/users/${user.id}/admin")).andExpect(status().isNoContent)

        mockMvc
            .perform(delete("/offboard/account").with(jwt().jwt(signIn("leave-self"))).with(csrf()))
            .andExpect(status().isOk)

        assertThat(roles.findAll().filter { it.systemUserId == user.id }).isEmpty()
    }

    @Test
    fun `an unknown user should not be found`() {
        asAdmin(get("/admin/users/nobody/offboarding")).andExpect(status().isNotFound)
        asAdmin(delete("/admin/users/nobody")).andExpect(status().isNotFound)
        asAdmin(put("/admin/users/nobody/admin")).andExpect(status().isNotFound)
    }

    @Test
    fun `a non-administrator should manage no one`() {
        val user = registered("not-allowed")
        val caller = jwt().jwt(signIn("not-allowed"))

        listOf(
            get("/admin/users/${user.id}/offboarding"),
            delete("/admin/users/${user.id}"),
            put("/admin/users/${user.id}/admin"),
            delete("/admin/users/${user.id}/admin")
        ).forEach { mockMvc.perform(it.with(caller).with(csrf())).andExpect(status().isForbidden) }

        assertThat(systemUsers.findById(user.id).get().active).isTrue()
    }
}