package com.beancounter.marketdata.institution

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Institution
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.utils.ASSET_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * An owned asset names one of its owner's institutions: set on create and update,
 * left alone when the request omits it, cleared by a blank, never another user's.
 */
@SpringMvcDbTest
internal class AssetInstitutionLinkTest {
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

    @Autowired
    private lateinit var institutionRepository: InstitutionRepository

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private fun login(id: String): SystemUser {
        val user = SystemUser(id = id, email = "$id@test.com")
        mockAuthConfig.login(user, registration)
        return user
    }

    private fun institution(
        owner: SystemUser,
        name: String
    ): Institution = institutionRepository.save(Institution(name = name, owner = owner))

    private fun account(
        owner: SystemUser,
        code: String,
        institutionId: String? = null
    ): Asset =
        assetService
            .handle(
                AssetRequest(
                    mapOf(
                        code to
                            AssetInput
                                .toAccount(USD, code, "Account $code", owner.id)
                                .copy(institutionId = institutionId)
                    )
                )
            ).data
            .getValue(code)

    private fun patchAsset(
        user: SystemUser,
        assetId: String,
        body: String
    ): ResultActions =
        mockMvc.perform(
            patch("$ASSET_ROOT/me/{assetId}", assetId)
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
                .content(body)
                .contentType(APPLICATION_JSON)
        )

    private fun update(institutionId: String?): String {
        val link = institutionId?.let { ""","institutionId":"$it"""" } ?: ""
        return """{"market":"PRIVATE","code":"","category":"${AssetCategory.ACCOUNT}"$link}"""
    }

    private fun storedLink(assetId: String): String? = assetRepository.findById(assetId).get().institutionId

    @Test
    fun `should link a new asset to the owner's institution on create`() {
        val user = login("link-create")
        val bank = institution(user, "Create Bank")

        val asset = account(user, "LINK-CREATE", bank.id)

        assertThat(storedLink(asset.id)).isEqualTo(bank.id)
    }

    @Test
    fun `should reject a new asset that names another user's institution`() {
        val other = login("link-create-other")
        val foreign = institution(other, "Foreign Bank")
        val user = login("link-create-owner")

        assertThatThrownBy { account(user, "LINK-CREATE-FOREIGN", foreign.id) }
            .isInstanceOf(BusinessException::class.java)
    }

    @Test
    fun `should set the institution on update`() {
        val user = login("link-set")
        val bank = institution(user, "Set Bank")
        val asset = account(user, "LINK-SET")

        patchAsset(user, asset.id, update(bank.id))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.institutionId").value(bank.id))

        assertThat(storedLink(asset.id)).isEqualTo(bank.id)
    }

    @Test
    fun `should link an asset to a shared institution on create and on update`() {
        val user = login("link-shared")
        val catalogue = institutionRepository.save(Institution(name = "Link Shared Bank"))
        val created = account(user, "LINK-SHARED-NEW", catalogue.id)
        val updated = account(user, "LINK-SHARED-SET")

        patchAsset(user, updated.id, update(catalogue.id))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.institutionId").value(catalogue.id))

        assertThat(storedLink(created.id)).isEqualTo(catalogue.id)
        assertThat(storedLink(updated.id)).isEqualTo(catalogue.id)
    }

    @Test
    fun `should leave the institution when an update omits it`() {
        val user = login("link-leave")
        val bank = institution(user, "Leave Bank")
        val asset = account(user, "LINK-LEAVE", bank.id)

        patchAsset(user, asset.id, update(null)).andExpect(status().isOk)

        assertThat(storedLink(asset.id)).isEqualTo(bank.id)
    }

    @Test
    fun `should clear the institution when an update sends a blank`() {
        val user = login("link-clear")
        val bank = institution(user, "Clear Bank")
        val asset = account(user, "LINK-CLEAR", bank.id)

        patchAsset(user, asset.id, update(""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.institutionId").doesNotExist())

        assertThat(storedLink(asset.id)).isNull()
    }

    @Test
    fun `should reject an update that names another user's institution`() {
        val other = login("link-foreign-other")
        val foreign = institution(other, "Foreign Update Bank")
        val user = login("link-foreign-owner")
        val bank = institution(user, "Own Bank")
        val asset = account(user, "LINK-FOREIGN", bank.id)

        patchAsset(user, asset.id, update(foreign.id)).andExpect(status().isBadRequest)

        assertThat(storedLink(asset.id)).isEqualTo(bank.id)
    }
}