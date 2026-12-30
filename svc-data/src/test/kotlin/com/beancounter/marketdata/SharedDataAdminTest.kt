package com.beancounter.marketdata

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.TokenUtils
import com.beancounter.auth.model.Registration
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.accounting.AccountingTypeRepository
import com.beancounter.marketdata.assets.accounting.AccountingTypeService
import com.beancounter.marketdata.classification.ClassificationService
import com.beancounter.marketdata.classification.ClassificationTaxonomy
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put

private const val ACCOUNTING_TYPES = "/admin/accounting-types"
private const val ORIGINAL = "Original Sector"
private const val PLANTED = "Planted Sector"

/** What every user sees, sectors and accounting types, is changed by an admin alone. */
@SpringMvcDbTest
internal class SharedDataAdminTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var tokenUtils: TokenUtils

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @Autowired
    private lateinit var classificationService: ClassificationService

    @Autowired
    private lateinit var taxonomy: ClassificationTaxonomy

    @Autowired
    private lateinit var accountingTypeService: AccountingTypeService

    @Autowired
    private lateinit var accountingTypeRepository: AccountingTypeRepository

    private val user = SystemUser(id = "shared-data-user", email = "shared-data-user@test.com")
    private val userOnly: Jwt by lazy { tokenUtils.getUserOnlyToken(user) }
    private val admin: Jwt by lazy { mockAuthConfig.getUserToken(user) }

    @BeforeEach
    fun `register the user`() {
        mockAuthConfig.login(user, registration)
    }

    private fun call(
        token: Jwt,
        request: MockHttpServletRequestBuilder,
        body: Any? = null
    ): Int {
        request.with(jwt().jwt(token)).with(csrf()).contentType(APPLICATION_JSON)
        body?.let { request.content(objectMapper.writeValueAsBytes(it)) }
        return mockMvc
            .perform(request)
            .andReturn()
            .response.status
    }

    /** An asset in [ORIGINAL]: public without an [owner], private with one. */
    private fun classified(owner: SystemUser? = null): Asset {
        val id = KeyGenUtils().id
        val asset =
            assetRepository.save(
                if (owner == null) {
                    Asset(code = id, id = id, market = NASDAQ, marketCode = NASDAQ.code)
                } else {
                    Asset(
                        code = id,
                        id = id,
                        market = PRIVATE,
                        marketCode = PRIVATE.code,
                        systemUser = owner
                    )
                }
            )
        classificationService.setManualClassification(asset.id, ORIGINAL)
        return asset
    }

    private fun sectorOf(asset: Asset) = classificationService.getClassifications(asset.id).map { it.item.name }

    private fun setSector(
        token: Jwt,
        asset: Asset
    ) = call(token, put("/classifications/${asset.id}"), mapOf("sector" to PLANTED))

    @Test
    fun `should refuse a user who sets the sector of a public asset`() {
        val asset = classified()

        assertThat(setSector(userOnly, asset)).isEqualTo(403)
        assertThat(sectorOf(asset)).containsExactly(ORIGINAL)
    }

    @Test
    fun `should let an admin set the sector of a public asset`() {
        val asset = classified()

        assertThat(setSector(admin, asset)).isEqualTo(200)
        assertThat(sectorOf(asset)).containsExactly(PLANTED)
    }

    @Test
    fun `should let a user set the sector of their own asset`() {
        val asset = classified(user)

        assertThat(setSector(userOnly, asset)).isEqualTo(200)
        assertThat(sectorOf(asset)).containsExactly(PLANTED)
    }

    @Test
    fun `should not rename a shared sector when a user writes it differently on their own asset`() {
        val public = classified()
        val own = classified(user)

        val status = call(userOnly, put("/classifications/${own.id}"), mapOf("sector" to ORIGINAL.lowercase()))

        assertThat(status).isEqualTo(200)
        assertThat(sectorOf(public)).containsExactly(ORIGINAL)
    }

    @Test
    fun `should delete a sector for an admin and not for a user`() {
        val asset = classified()
        val code = taxonomy.getAllSectors().first { it.name == ORIGINAL }.code
        val request = "/classifications/sectors/$code"

        assertThat(call(userOnly, delete(request))).isEqualTo(403)
        assertThat(sectorOf(asset)).containsExactly(ORIGINAL)

        assertThat(call(admin, delete(request))).isEqualTo(200)
        assertThat(sectorOf(asset)).isEmpty()
    }

    @Test
    fun `should refuse a user every change to an accounting type`() {
        val kept = accountingTypeService.getOrCreate("SHARED-KEPT", USD, boardLot = 10)

        val created =
            call(userOnly, post(ACCOUNTING_TYPES), mapOf("category" to "SHARED-NEW", "currency" to USD.code))
        val updated = call(userOnly, patch("$ACCOUNTING_TYPES/${kept.id}"), mapOf("boardLot" to 99))
        val deleted = call(userOnly, delete("$ACCOUNTING_TYPES/${kept.id}"))

        assertThat(listOf(created, updated, deleted)).containsOnly(403)
        assertThat(accountingTypeRepository.findByCategoryAndCurrency("SHARED-NEW", USD)).isEmpty
        assertThat(accountingTypeService.findById(kept.id).boardLot).isEqualTo(10)
    }

    @Test
    fun `should let a user read accounting types`() {
        val type = accountingTypeService.getOrCreate("SHARED-READ", USD)

        assertThat(call(userOnly, get(ACCOUNTING_TYPES))).isEqualTo(200)
        assertThat(call(userOnly, get("$ACCOUNTING_TYPES/${type.id}"))).isEqualTo(200)
    }

    private companion object {
        val PRIVATE = Market(PrivateMarketDataProvider.ID)
    }
}