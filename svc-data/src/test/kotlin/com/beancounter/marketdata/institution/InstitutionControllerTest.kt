package com.beancounter.marketdata.institution

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private const val INSTITUTIONS = "/institutions"
private const val NAME_COLUMN_LENGTH = 255

/**
 * Institutions over HTTP: a user creates, renames and deletes their own, and never
 * sees or changes another user's.
 */
@SpringMvcDbTest
internal class InstitutionControllerTest {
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

    private fun postName(
        user: SystemUser,
        name: String
    ): ResultActions =
        mockMvc.perform(
            post(INSTITUTIONS)
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
                .content("""{"name":"$name"}""")
                .contentType(APPLICATION_JSON)
        )

    private fun patchBody(
        user: SystemUser,
        id: String,
        body: String
    ): ResultActions =
        mockMvc.perform(
            patch("$INSTITUTIONS/{id}", id)
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
                .content(body)
                .contentType(APPLICATION_JSON)
        )

    private fun deleteBy(
        user: SystemUser,
        id: String
    ): ResultActions =
        mockMvc.perform(
            delete("$INSTITUTIONS/{id}", id)
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
        )

    private fun create(
        user: SystemUser,
        name: String
    ): String {
        val body =
            postName(user, name)
                .andExpect(status().isCreated)
                .andReturn()
                .response.contentAsString
        return JsonPath.read(body, "$.data.id")
    }

    private fun list(user: SystemUser): String =
        mockMvc
            .perform(get(INSTITUTIONS).with(jwt().jwt(mockAuthConfig.getUserToken(user))))
            .andExpect(status().isOk)
            .andReturn()
            .response.contentAsString

    private fun names(user: SystemUser): List<String> = JsonPath.read(list(user), "$.data[*].name")

    @Test
    fun `should create an institution with a trimmed name and return only its id and name`() {
        val user = login("inst-create")

        val body =
            postName(user, "  First Bank  ")
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.data.name").value("First Bank"))
                .andExpect(jsonPath("$.data.id").isNotEmpty)
                .andReturn()
                .response.contentAsString

        val fields: Map<String, Any> = JsonPath.read(body, "$.data")
        assertThat(fields.keys).containsExactlyInAnyOrder("id", "name")
    }

    @Test
    fun `should list only the caller's institutions ordered by name`() {
        val user = login("inst-list")
        val other = login("inst-list-other")
        create(user, "Zenith Funds")
        create(user, "Acme Bank")
        create(other, "Middle Bank")

        val body = list(user)

        assertThat(names(user)).containsExactly("Acme Bank", "Zenith Funds")
        assertThat(body).doesNotContain("owner").doesNotContain(user.email)
    }

    @Test
    fun `should reject a blank name`() {
        val user = login("inst-blank")

        postName(user, "   ").andExpect(status().isBadRequest)

        assertThat(names(user)).isEmpty()
    }

    @Test
    fun `should reject a name longer than the column`() {
        val user = login("inst-long")

        postName(user, "x".repeat(NAME_COLUMN_LENGTH + 1)).andExpect(status().isBadRequest)
        postName(user, "x".repeat(NAME_COLUMN_LENGTH)).andExpect(status().isCreated)
    }

    @Test
    fun `should reject a duplicate name for the same owner and allow it for another`() {
        val user = login("inst-dup")
        val other = login("inst-dup-other")
        create(user, "Shared Name")

        postName(user, " Shared Name ").andExpect(status().isBadRequest)
        postName(other, "Shared Name").andExpect(status().isCreated)

        assertThat(names(user)).containsExactly("Shared Name")
    }

    @Test
    fun `should rename an institution on patch`() {
        val user = login("inst-rename")
        val id = create(user, "Before")

        patchBody(user, id, """{"name":" After "}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(id))
            .andExpect(jsonPath("$.data.name").value("After"))

        assertThat(names(user)).containsExactly("After")
    }

    @Test
    fun `should leave the name when a patch omits it`() {
        val user = login("inst-patch-empty")
        val id = create(user, "Unchanged")

        patchBody(user, id, "{}")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.name").value("Unchanged"))
    }

    @Test
    fun `should reject a patch to a blank name or one the owner already uses`() {
        val user = login("inst-patch-bad")
        create(user, "Taken")
        val id = create(user, "Mine")

        patchBody(user, id, """{"name":"Taken"}""").andExpect(status().isBadRequest)
        patchBody(user, id, """{"name":" "}""").andExpect(status().isBadRequest)

        assertThat(names(user)).containsExactly("Mine", "Taken")
    }

    @Test
    fun `should hide another user's institution from list, patch and delete`() {
        val owner = login("inst-owner")
        val id = create(owner, "Private Bank")
        val intruder = login("inst-intruder")

        assertThat(names(intruder)).isEmpty()
        patchBody(intruder, id, """{"name":"Stolen"}""").andExpect(status().isBadRequest)
        deleteBy(intruder, id).andExpect(status().isBadRequest)

        assertThat(names(owner)).containsExactly("Private Bank")
    }

    @Test
    fun `should delete an institution and clear the link on its assets`() {
        val user = login("inst-delete")
        val id = create(user, "Closing Bank")
        val asset =
            assetService
                .handle(
                    AssetRequest(
                        mapOf(
                            "a" to
                                AssetInput
                                    .toAccount(USD, "INST-DEL-ACC", "Linked", user.id)
                                    .copy(institutionId = id)
                        )
                    )
                ).data
                .getValue("a")
        assertThat(assetRepository.findById(asset.id).get().institutionId).isEqualTo(id)

        deleteBy(user, id).andExpect(status().isNoContent)

        assertThat(names(user)).isEmpty()
        assertThat(assetRepository.findById(asset.id).get().institutionId).isNull()
    }

    @Test
    fun `should return 403 when the token has neither the user nor the system authority`() {
        val user = login("inst-guard")

        mockMvc
            .perform(
                get(INSTITUTIONS)
                    .with(
                        jwt()
                            .jwt(mockAuthConfig.getUserToken(user))
                            .authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_ADMIN))
                    )
            ).andExpect(status().isForbidden)
    }
}