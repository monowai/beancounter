package com.beancounter.marketdata.assets.valuation

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.UserPreferencesRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Institution
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.Status
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.EUR
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.NZD
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.assets.privateasset.PolicyType
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfig
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfigRepository
import com.beancounter.marketdata.assets.privateasset.PrivateAssetSubAccount
import com.beancounter.marketdata.institution.InstitutionRepository
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.price.OffMarketPrices
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import com.beancounter.marketdata.registration.UserPreferencesService
import com.beancounter.marketdata.trn.TrnRepository
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val VALUATIONS = "/assets/valuations"
private const val MISSING = "/assets/institutions/missing"
private const val DEFAULT_STALE_DAYS = 30
private const val MAX_CONFIRM = 500
private const val HELD_SINCE_DAYS = 400L
private const val INACTIVE = ""","status":"Inactive""""
private const val ACTIVE = ""","status":"Active""""

/**
 * Which of the caller's user-valued assets are due for revaluation, and confirming
 * that their values still stand.
 */
@SpringMvcDbTest
internal class ValuationControllerTest {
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

    @Autowired
    private lateinit var portfolioRepository: PortfolioRepository

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var userPreferencesService: UserPreferencesService

    @Autowired
    private lateinit var configRepository: PrivateAssetConfigRepository

    @Autowired
    private lateinit var offMarketPrices: OffMarketPrices

    @Autowired
    private lateinit var dateUtils: DateUtils

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private val today: LocalDate
        get() = dateUtils.date

    private fun login(id: String): SystemUser {
        val user = SystemUser(id = id, email = "$id@test.com")
        mockAuthConfig.login(user, registration)
        return user
    }

    private fun owned(
        owner: SystemUser,
        code: String,
        category: String = AssetCategory.ACCOUNT,
        currency: Currency = USD,
        name: String = "Asset $code",
        institutionId: String? = null,
        held: Boolean = true
    ): Asset {
        val asset = unheld(owner, code, category, currency, name, institutionId)
        if (held) {
            trn(portfolio(owner), asset)
        }
        return asset
    }

    /** An owned asset no portfolio holds: no trn names it. */
    private fun unheld(
        owner: SystemUser,
        code: String,
        category: String = AssetCategory.ACCOUNT,
        currency: Currency = USD,
        name: String = "Asset $code",
        institutionId: String? = null
    ): Asset =
        assetService
            .handle(
                AssetRequest(
                    mapOf(
                        code to
                            AssetInput(
                                market = PrivateMarketDataProvider.ID,
                                code = code,
                                name = name,
                                currency = currency.code,
                                category = category,
                                owner = owner.id,
                                institutionId = institutionId
                            )
                    )
                )
            ).data
            .getValue(code)

    /** The owner's portfolio of that code, made on first use. */
    private fun portfolio(
        owner: SystemUser,
        code: String = "main",
        active: Boolean = true
    ): Portfolio {
        val id = "${owner.id}-$code"
        return portfolioRepository
            .findById(id)
            .orElseGet { portfolioRepository.save(Portfolio(id = id, active = active, currency = USD, owner = owner)) }
    }

    /** A portfolio [client] owns and shares, with full access, with [manager]. */
    private fun managed(
        client: SystemUser,
        manager: SystemUser
    ): Portfolio {
        val shared = portfolio(client, "shared")
        portfolioShareRepository.save(
            PortfolioShare(
                portfolio = shared,
                sharedWith = manager,
                accessLevel = ShareAccessLevel.FULL,
                status = ShareStatus.ACTIVE,
                createdBy = client
            )
        )
        return shared
    }

    private fun portfolioIds(
        body: String,
        asset: Asset
    ): List<String> = JsonPath.read(body, "$.data.assets[?(@.assetId == '${asset.id}')].portfolioIds[*]")

    /** A trn in [asset], or settling through it when [settles] names the asset traded. */
    private fun trn(
        portfolio: Portfolio,
        asset: Asset,
        trnType: TrnType = TrnType.DEPOSIT,
        tradeDate: LocalDate = today.minusDays(HELD_SINCE_DAYS),
        status: TrnStatus = TrnStatus.SETTLED,
        settles: Asset? = null
    ): Trn =
        trnRepository.save(
            Trn(
                trnType = trnType,
                tradeDate = tradeDate,
                asset = settles ?: asset,
                callerRef = CallerRef("VAL", portfolio.id, UUID.randomUUID().toString()),
                cashAsset = if (settles == null) null else asset,
                portfolio = portfolio,
                status = status
            )
        )

    private fun valued(
        asset: Asset,
        daysAgo: Long
    ): Asset {
        assetRepository.stampValuedAt(listOf(asset.id), today.minusDays(daysAgo))
        return asset
    }

    private fun valuations(user: SystemUser): String =
        mockMvc
            .perform(get(VALUATIONS).with(jwt().jwt(mockAuthConfig.getUserToken(user))))
            .andExpect(status().isOk)
            .andReturn()
            .response.contentAsString

    private fun confirm(
        user: SystemUser,
        assetIds: List<String>
    ): ResultActions =
        mockMvc.perform(
            post("$VALUATIONS/confirm")
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
                .content("""{"assetIds":[${assetIds.joinToString(",") { "\"$it\"" }}]}""")
                .contentType(APPLICATION_JSON)
        )

    private fun order(
        user: SystemUser,
        assetIds: List<String>
    ): ResultActions =
        mockMvc.perform(
            put("$VALUATIONS/order")
                .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                .with(csrf())
                .content("""{"assetIds":[${assetIds.joinToString(",") { "\"$it\"" }}]}""")
                .contentType(APPLICATION_JSON)
        )

    private fun storedOrder(asset: Asset): Int? = assetRepository.findById(asset.id).get().valuationOrder

    private fun row(
        body: String,
        asset: Asset
    ): Map<String, Any> =
        JsonPath
            .read<List<Map<String, Any>>>(body, "$.data.assets[?(@.assetId == '${asset.id}')]")
            .single()

    private fun storedValuedAt(asset: Asset): LocalDate? = assetRepository.findById(asset.id).get().valuedAt

    @Test
    fun `should mark an asset due when it has never been valued`() {
        val user = login("val-never")
        val asset = owned(user, "VAL-NEVER")

        val body = valuations(user)

        assertThat(JsonPath.read<Int>(body, "$.data.staleDays")).isEqualTo(DEFAULT_STALE_DAYS)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
        assertThat(row(body, asset))
            .containsEntry("due", true)
            .doesNotContainKeys("valuedAt", "institutionId", "institutionName")
    }

    @Test
    fun `should mark an asset due when it was valued before the stale window`() {
        val user = login("val-old")
        val asset = valued(owned(user, "VAL-OLD"), DEFAULT_STALE_DAYS + 1L)

        val body = valuations(user)

        assertThat(row(body, asset))
            .containsEntry("due", true)
            .containsEntry("valuedAt", today.minusDays(DEFAULT_STALE_DAYS + 1L).toString())
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
    }

    @Test
    fun `should not mark an asset due when it was valued on the first day of the stale window`() {
        val user = login("val-boundary")
        val asset = valued(owned(user, "VAL-BOUNDARY"), DEFAULT_STALE_DAYS.toLong())

        val body = valuations(user)

        assertThat(row(body, asset)).containsEntry("due", false)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(0)
    }

    @Test
    fun `should not mark an asset due when it was valued inside the stale window`() {
        val user = login("val-fresh")
        val asset = valued(owned(user, "VAL-FRESH"), 3)

        assertThat(row(valuations(user), asset)).containsEntry("due", false)
    }

    @Test
    fun `should use the owner's stale window in place of the default`() {
        val user = login("val-pref")
        val shortWindow = 7
        userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = shortWindow))
        val stale = valued(owned(user, "VAL-PREF-STALE"), shortWindow + 1L)
        val fresh = valued(owned(user, "VAL-PREF-FRESH"), shortWindow.toLong())

        val body = valuations(user)

        assertThat(JsonPath.read<Int>(body, "$.data.staleDays")).isEqualTo(shortWindow)
        assertThat(row(body, stale)).containsEntry("due", true)
        assertThat(row(body, fresh)).containsEntry("due", false)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
    }

    @Test
    fun `should list accounts and private funds with the display code and currency`() {
        val user = login("val-shape")
        val bank = institutionRepository.save(Institution(name = "Alpha Bank", owner = user))
        val manager = institutionRepository.save(Institution(name = "beta Funds", owner = user))
        val loose = owned(user, "VAL-LOOSE", name = "Aardvark Loose")
        val fund = owned(user, "VAL-FUND", AssetCategory.MUTUAL_FUND, NZD, "Growth Fund", manager.id)
        val savings = valued(owned(user, "VAL-SAVE", name = "Savings", institutionId = bank.id), 2)
        val current = owned(user, "VAL-CURR", name = "current", institutionId = bank.id)

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId"))
            .containsExactly(current.id, savings.id, fund.id, loose.id)
        assertThat(row(body, savings))
            .containsEntry("code", "VAL-SAVE")
            .containsEntry("name", "Savings")
            .containsEntry("category", AssetCategory.ACCOUNT)
            .containsEntry("currency", USD.code)
            .containsEntry("institutionId", bank.id)
            .containsEntry("institutionName", "Alpha Bank")
            .containsEntry("valuedAt", today.minusDays(2).toString())
            .containsEntry("due", false)
        assertThat(row(body, fund))
            .containsEntry("category", AssetCategory.MUTUAL_FUND)
            .containsEntry("currency", NZD.code)
            .containsEntry("institutionName", "beta Funds")
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(3)
    }

    @Test
    fun `should give each listed asset the country its currency names, and null for one that names none`() {
        val user = login("val-country")
        val us = owned(user, "VAL-CTRY-US", name = "A Dollar")
        val nz = owned(user, "VAL-CTRY-NZ", AssetCategory.MUTUAL_FUND, NZD, "B Kiwi")
        val euro = owned(user, "VAL-CTRY-EUR", currency = EUR, name = "C Euro")

        val body = valuations(user)

        assertThat(row(body, us)).containsEntry("country", "US")
        assertThat(row(body, nz)).containsEntry("country", "NZ")
        assertThat(row(body, euro)).containsEntry("country", null)
    }

    @Test
    fun `should carry the institution's country, and null for an asset with no institution or no country`() {
        val user = login("val-inst-country")
        val bank = institutionRepository.save(Institution(name = "Gamma Bank", owner = user, countryCode = "NZ"))
        val bare = institutionRepository.save(Institution(name = "Delta Bank", owner = user))
        val banked = owned(user, "VAL-ICTRY-NZ", name = "A Banked", institutionId = bank.id)
        val noCountry = owned(user, "VAL-ICTRY-NONE", name = "B Bare", institutionId = bare.id)
        val loose = owned(user, "VAL-ICTRY-LOOSE", name = "C Loose")

        val body = valuations(user)

        assertThat(row(body, banked))
            .containsEntry("institutionName", "Gamma Bank")
            .containsEntry("institutionCountry", "NZ")
        assertThat(row(body, noCountry))
            .containsEntry("institutionName", "Delta Bank")
            .containsEntry("institutionCountry", null)
        assertThat(row(body, loose))
            .doesNotContainKey("institutionName")
            .containsEntry("institutionCountry", null)
    }

    @Test
    fun `should list each institution's assets together, institutions by their longest unvalued asset`() {
        val user = login("val-order")
        val alpha = institutionRepository.save(Institution(name = "alpha Bank", owner = user))
        val beta = institutionRepository.save(Institution(name = "Beta Funds", owner = user))
        val sameDay = 5L
        val noInstitution = valued(owned(user, "VAL-ORD-NONE", name = "Aardvark"), sameDay)
        val betaSameDay = valued(owned(user, "VAL-ORD-BETA", name = "Aardvark", institutionId = beta.id), sameDay)
        val alphaBanana = valued(owned(user, "VAL-ORD-BANANA", name = "Banana", institutionId = alpha.id), sameDay)
        val alphaApple = valued(owned(user, "VAL-ORD-APPLE", name = "apple", institutionId = alpha.id), sameDay)
        val recent = valued(owned(user, "VAL-ORD-RECENT", name = "Aardvark", institutionId = alpha.id), 1)
        val older = valued(owned(user, "VAL-ORD-OLDER", name = "Zebra", institutionId = beta.id), 20)
        val oldest = valued(owned(user, "VAL-ORD-OLDEST", name = "Zebra"), 40)
        val never = owned(user, "VAL-ORD-NEVER", name = "Zebra", institutionId = beta.id)

        assertThat(JsonPath.read<List<String>>(valuations(user), "$.data.assets[*].code"))
            .containsExactly(
                AssetTraits.ownedCode(never.code),
                AssetTraits.ownedCode(older.code),
                AssetTraits.ownedCode(betaSameDay.code),
                AssetTraits.ownedCode(oldest.code),
                AssetTraits.ownedCode(noInstitution.code),
                AssetTraits.ownedCode(alphaApple.code),
                AssetTraits.ownedCode(alphaBanana.code),
                AssetTraits.ownedCode(recent.code)
            )
    }

    @Test
    fun `should list an institution's assets in the order its owner stored, ahead of the rest`() {
        val user = login("val-pref-list")
        val bank = institutionRepository.save(Institution(name = "Pref Bank", owner = user))
        val never = owned(user, "VAL-PREF-NEVER", name = "Aardvark", institutionId = bank.id)
        val old = valued(owned(user, "VAL-PREF-OLD", name = "Badger", institutionId = bank.id), 20)
        val recent = valued(owned(user, "VAL-PREF-RECENT", name = "Civet", institutionId = bank.id), 1)
        val unordered = valued(owned(user, "VAL-PREF-REST", name = "Dingo", institutionId = bank.id), 10)

        val body =
            order(user, listOf(recent.id, old.id, never.id))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId"))
            .containsExactly(recent.id, old.id, never.id, unordered.id)
        assertThat(listedIds(user)).containsExactly(recent.id, old.id, never.id, unordered.id)
    }

    @Test
    fun `should put an institution's assets a later order leaves out after the ones it names`() {
        val user = login("val-pref-partial")
        val bank = institutionRepository.save(Institution(name = "Partial Bank", owner = user))
        val never = owned(user, "VAL-PREFP-NEVER", institutionId = bank.id)
        val old = valued(owned(user, "VAL-PREFP-OLD", institutionId = bank.id), 20)
        val recent = valued(owned(user, "VAL-PREFP-RECENT", institutionId = bank.id), 1)
        order(user, listOf(never.id, old.id, recent.id)).andExpect(status().isOk)

        order(user, listOf(recent.id, old.id)).andExpect(status().isOk)

        assertThat(listedIds(user)).containsExactly(recent.id, old.id, never.id)
        assertThat(storedOrder(never)).isNull()
    }

    @Test
    fun `should give a repeated id its first place in an order`() {
        val user = login("val-pref-repeat")
        val bank = institutionRepository.save(Institution(name = "Repeat Bank", owner = user))
        val a = owned(user, "VAL-PREFD-A", institutionId = bank.id)
        val b = owned(user, "VAL-PREFD-B", institutionId = bank.id)

        order(user, listOf(a.id, b.id, a.id)).andExpect(status().isOk)

        assertThat(listOf(a, b).map { storedOrder(it) }).containsExactly(0, 1)
    }

    @Test
    fun `should keep the stored order when an asset is confirmed`() {
        val user = login("val-pref-confirm")
        val bank = institutionRepository.save(Institution(name = "Keep Bank", owner = user))
        val first = owned(user, "VAL-PREFC-FIRST", institutionId = bank.id)
        val second = owned(user, "VAL-PREFC-SECOND", institutionId = bank.id)
        order(user, listOf(first.id, second.id)).andExpect(status().isOk)

        confirm(user, listOf(first.id)).andExpect(status().isOk)

        assertThat(listedIds(user)).containsExactly(first.id, second.id)
    }

    @Test
    fun `should refuse an order across institutions or naming an asset not listed, storing nothing`() {
        val other = login("val-pref-other")
        val foreign = owned(other, "VAL-PREFR-FOREIGN")
        val user = login("val-pref-refuse")
        val bank = institutionRepository.save(Institution(name = "One Bank", owner = user))
        val fund = institutionRepository.save(Institution(name = "Two Funds", owner = user))
        val a = owned(user, "VAL-PREFR-A", institutionId = bank.id)
        val b = owned(user, "VAL-PREFR-B", institutionId = bank.id)
        val c = owned(user, "VAL-PREFR-C", institutionId = fund.id)

        order(user, listOf(b.id, c.id)).andExpect(status().isBadRequest)
        order(user, listOf(b.id, foreign.id)).andExpect(status().isBadRequest)
        order(user, emptyList()).andExpect(status().isBadRequest)

        assertThat(listOf(a, b, c, foreign).map { storedOrder(it) }).containsOnlyNulls()
    }

    @Test
    fun `should forget an asset's place when it moves to another institution`() {
        val user = login("val-pref-move")
        val bank = institutionRepository.save(Institution(name = "From Bank", owner = user))
        val fund = institutionRepository.save(Institution(name = "To Funds", owner = user))
        val moving = owned(user, "VAL-PREFM-MOVING", institutionId = bank.id)
        order(user, listOf(moving.id)).andExpect(status().isOk)
        assertThat(storedOrder(moving)).isEqualTo(0)

        patchStatus(user, moving.id, ""","institutionId":"${fund.id}"""").andExpect(status().isOk)

        assertThat(storedOrder(moving)).isNull()
    }

    @Test
    fun `should list an asset last once its value is confirmed`() {
        val user = login("val-order-confirm")
        val first = owned(user, "VAL-ORDC-FIRST", name = "Aardvark")
        val second = owned(user, "VAL-ORDC-SECOND", name = "Badger")
        val third = valued(owned(user, "VAL-ORDC-THIRD", name = "Civet"), 3)
        assertThat(listedIds(user)).containsExactly(first.id, second.id, third.id)

        val body =
            confirm(user, listOf(first.id))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId"))
            .containsExactly(second.id, third.id, first.id)
        assertThat(listedIds(user)).containsExactly(second.id, third.id, first.id)
    }

    @Test
    fun `should leave out other users' assets and assets outside the valued set`() {
        val other = login("val-scope-other")
        owned(other, "VAL-SCOPE-OTHER")
        val user = login("val-scope")
        val account = owned(user, "VAL-SCOPE-ACC")
        owned(user, "VAL-SCOPE-RE", AssetCategory.RE)
        owned(user, "VAL-SCOPE-CASH", AssetCategory.CASH)
        assetRepository.save(
            Asset(
                code = "VAL-SCOPE-LISTED",
                id = "val-scope-listed",
                market = NASDAQ,
                category = AssetCategory.ACCOUNT,
                systemUser = user
            )
        )
        assetRepository.save(
            Asset(
                code = "VAL-SCOPE-CLOSED",
                id = "val-scope-closed",
                market = Market(PrivateMarketDataProvider.ID),
                category = AssetCategory.ACCOUNT,
                systemUser = user,
                status = Status.Inactive
            )
        )

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).containsExactly(account.id)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
    }

    /** Gives [asset] a config, with a bucket when [bucketed]: a composite (CPF) one. */
    private fun configured(
        asset: Asset,
        bucketed: Boolean
    ): Asset {
        configRepository.save(
            PrivateAssetConfig(
                assetId = asset.id,
                policyType = if (bucketed) PolicyType.CPF else null,
                subAccounts =
                    if (bucketed) {
                        mutableListOf(PrivateAssetSubAccount(assetId = asset.id, code = "OA", balance = BigDecimal.TEN))
                    } else {
                        mutableListOf()
                    }
            )
        )
        return asset
    }

    @Test
    fun `should list a retirement fund the owner holds, entered as a value`() {
        val user = login("val-policy")
        val plain = owned(user, "VAL-POLICY", AssetCategory.POLICY, name = "A Pension")
        val configured = configured(owned(user, "VAL-POLICY-CFG", AssetCategory.POLICY, name = "B Pension"), false)
        val account = owned(user, "VAL-POLICY-ACC", name = "C Account")

        val body = valuations(user)

        assertThat(row(body, plain))
            .containsEntry("category", AssetCategory.POLICY)
            .containsEntry("entry", ValuationEntry.VALUE.name)
            .containsEntry("due", true)
        assertThat(row(body, configured)).containsEntry("entry", ValuationEntry.VALUE.name)
        assertThat(row(body, account)).containsEntry("entry", ValuationEntry.VALUE.name)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(3)
    }

    @Test
    fun `should mark a bucketed retirement fund as entered through its buckets`() {
        val user = login("val-bucketed")
        val cpf = configured(owned(user, "VAL-BUCKETED", AssetCategory.POLICY), true)

        assertThat(row(valuations(user), cpf))
            .containsEntry("category", AssetCategory.POLICY)
            .containsEntry("entry", ValuationEntry.EDIT.name)
    }

    @Test
    fun `should mark a retirement fund due by its valued date and confirm it`() {
        val user = login("val-policy-due")
        val stale = valued(configured(owned(user, "VAL-POLICY-STALE", AssetCategory.POLICY), true), 40)
        val fresh = valued(owned(user, "VAL-POLICY-FRESH", AssetCategory.POLICY), 2)

        val body = valuations(user)

        assertThat(row(body, stale)).containsEntry("due", true)
        assertThat(row(body, fresh)).containsEntry("due", false)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
        confirm(user, listOf(stale.id)).andExpect(status().isOk)
        assertThat(storedValuedAt(stale)).isEqualTo(today)
    }

    @Test
    fun `should leave out another user's retirement fund and one held only in a managed portfolio`() {
        val other = login("val-policy-other")
        owned(other, "VAL-POLICY-OTHER", AssetCategory.POLICY)
        val client = login("val-policy-client")
        val user = login("val-policy-scope")
        val managedFund = unheld(user, "VAL-POLICY-MANAGED", AssetCategory.POLICY)
        trn(managed(client, user), managedFund)
        unheld(user, "VAL-POLICY-UNHELD", AssetCategory.POLICY)

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).isEmpty()
        confirm(user, listOf(managedFund.id)).andExpect(status().isBadRequest)
    }

    @Test
    fun `should leave out an asset no portfolio holds and not count it as due`() {
        val user = login("val-unheld")
        val held = owned(user, "VAL-UNHELD-KEPT")
        unheld(user, "VAL-UNHELD-GONE")

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).containsExactly(held.id)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
    }

    @Test
    fun `should list an account that only settles another trn`() {
        val user = login("val-settles")
        val account = unheld(user, "VAL-SETTLES")
        val equity = assetRepository.save(Asset(code = "VAL-SETTLES-EQ", id = "val-settles-eq", market = NASDAQ))
        trn(portfolio(user), account, TrnType.BUY, settles = equity)

        assertThat(listedIds(user)).containsExactly(account.id)
    }

    @Test
    fun `should leave out an asset held only in an inactive portfolio`() {
        val user = login("val-inactive")
        val account = unheld(user, "VAL-INACTIVE")
        trn(portfolio(user, "closed", active = false), account)

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).isEmpty()
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(0)
    }

    @Test
    fun `should leave out an asset whose only trn is dated after today`() {
        val user = login("val-future")
        val account = unheld(user, "VAL-FUTURE")
        trn(portfolio(user), account, tradeDate = today.plusDays(1))

        assertThat(listedIds(user)).isEmpty()
    }

    @Test
    fun `should list an asset whose first trn is dated today`() {
        val user = login("val-today")
        val account = unheld(user, "VAL-TODAY")
        trn(portfolio(user), account, tradeDate = today)

        assertThat(listedIds(user)).containsExactly(account.id)
    }

    @Test
    fun `should list an asset whose only trn is proposed`() {
        val user = login("val-proposed")
        val account = unheld(user, "VAL-PROPOSED")
        trn(portfolio(user), account, status = TrnStatus.PROPOSED)

        assertThat(listedIds(user)).containsExactly(account.id)
    }

    @Test
    fun `should list a private fund a portfolio bought`() {
        val user = login("val-fund-buy")
        val fund = unheld(user, "VAL-FUND-BUY", AssetCategory.MUTUAL_FUND)
        trn(portfolio(user), fund, TrnType.BUY)

        assertThat(listedIds(user)).containsExactly(fund.id)
    }

    @Test
    fun `should stamp nothing when a confirmed id is an asset no portfolio holds`() {
        val user = login("val-unheld-confirm")
        val held = owned(user, "VAL-UNHELD-CONFIRM-KEPT")
        val loose = unheld(user, "VAL-UNHELD-CONFIRM-GONE")

        confirm(user, listOf(held.id, loose.id))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value(ValuationService.NOT_LISTED))

        assertThat(storedValuedAt(held)).isNull()
        assertThat(storedValuedAt(loose)).isNull()
    }

    @Test
    fun `should name only the caller's own portfolio for an asset a managed portfolio also holds`() {
        val client = login("val-own-client")
        val user = login("val-own")
        val asset = unheld(user, "VAL-OWN")
        val own = portfolio(user)
        trn(own, asset)
        trn(managed(client, user), asset)

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).containsExactly(asset.id)
        assertThat(portfolioIds(body, asset)).containsExactly(own.id)
    }

    @Test
    fun `should leave out an asset held only in a managed portfolio and refuse to confirm it`() {
        val client = login("val-managed-client")
        val user = login("val-managed")
        val asset = unheld(user, "VAL-MANAGED")
        trn(managed(client, user), asset)

        val body = valuations(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).isEmpty()
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(0)
        confirm(user, listOf(asset.id))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value(ValuationService.NOT_LISTED))
        assertThat(storedValuedAt(asset)).isNull()
    }

    @Test
    fun `should name every own active portfolio that holds an asset, in id order`() {
        val user = login("val-two")
        val asset = unheld(user, "VAL-TWO")
        val second = portfolio(user, "b")
        val first = portfolio(user, "a")
        trn(second, asset)
        trn(first, asset)
        trn(first, asset, tradeDate = today)
        trn(portfolio(user, "closed", active = false), asset)

        val body = valuations(user)

        assertThat(portfolioIds(body, asset)).containsExactly(first.id, second.id)
        assertThat(portfolioIds(confirm(user, listOf(asset.id)).andReturn().response.contentAsString, asset))
            .containsExactly(first.id, second.id)
    }

    @Test
    fun `should stamp today on confirmed assets and return the updated list`() {
        val user = login("val-confirm")
        val never = owned(user, "VAL-CONFIRM-NEVER")
        val old = valued(owned(user, "VAL-CONFIRM-OLD"), 90)
        val untouched = owned(user, "VAL-CONFIRM-UNTOUCHED")

        val body =
            confirm(user, listOf(never.id, old.id))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString

        assertThat(row(body, never)).containsEntry("due", false).containsEntry("valuedAt", today.toString())
        assertThat(row(body, old)).containsEntry("due", false).containsEntry("valuedAt", today.toString())
        assertThat(row(body, untouched)).containsEntry("due", true)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
        assertThat(storedValuedAt(never)).isEqualTo(today)
        assertThat(body).isEqualTo(valuations(user))
    }

    @Test
    fun `should stamp nothing when a confirmed id is another user's asset`() {
        val other = login("val-foreign-other")
        val foreign = owned(other, "VAL-FOREIGN-OTHER")
        val user = login("val-foreign")
        val mine = owned(user, "VAL-FOREIGN-MINE")

        confirm(user, listOf(mine.id, foreign.id)).andExpect(status().isBadRequest)

        assertThat(storedValuedAt(mine)).isNull()
        assertThat(storedValuedAt(foreign)).isNull()
    }

    @Test
    fun `should stamp nothing when a confirmed id is the caller's asset outside the valued set`() {
        val user = login("val-outside")
        val house = owned(user, "VAL-OUTSIDE-RE", AssetCategory.RE)

        confirm(user, listOf(house.id)).andExpect(status().isBadRequest)

        assertThat(storedValuedAt(house)).isNull()
    }

    @Test
    fun `should reject an empty confirm and one over the size limit`() {
        val user = login("val-size")
        val asset = owned(user, "VAL-SIZE")

        confirm(user, emptyList()).andExpect(status().isBadRequest)
        confirm(user, List(MAX_CONFIRM + 1) { asset.id }).andExpect(status().isBadRequest)

        assertThat(storedValuedAt(asset)).isNull()
    }

    private fun patchStatus(
        caller: SystemUser,
        assetId: String,
        field: String
    ): ResultActions =
        mockMvc.perform(
            patch("/assets/me/{assetId}", assetId)
                .with(jwt().jwt(mockAuthConfig.getUserToken(caller)))
                .with(csrf())
                .content("""{"market":"PRIVATE","code":"","category":"${AssetCategory.ACCOUNT}"$field}""")
                .contentType(APPLICATION_JSON)
        )

    private fun listedIds(user: SystemUser): List<String> = JsonPath.read(valuations(user), "$.data.assets[*].assetId")

    private fun storedStatus(assetId: String): Status = assetRepository.findById(assetId).get().status

    @Test
    fun `should leave an asset its owner made inactive out of the list and the due count`() {
        val user = login("val-inact")
        val kept = owned(user, "VAL-INACT-KEPT")
        val gone = owned(user, "VAL-INACT-GONE")

        patchStatus(user, gone.id, INACTIVE)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("Inactive"))

        val body = valuations(user)
        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId")).containsExactly(kept.id)
        assertThat(JsonPath.read<Int>(body, "$.data.dueCount")).isEqualTo(1)
        assertThat(storedStatus(gone.id)).isEqualTo(Status.Inactive)
    }

    @Test
    fun `should list an asset again with its valued date when its owner makes it active`() {
        val user = login("val-react")
        val asset = valued(owned(user, "VAL-REACT"), 3)
        patchStatus(user, asset.id, INACTIVE).andExpect(status().isOk)
        assertThat(listedIds(user)).isEmpty()

        patchStatus(user, asset.id, ACTIVE)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("Active"))

        assertThat(row(valuations(user), asset))
            .containsEntry("valuedAt", today.minusDays(3).toString())
            .containsEntry("due", false)
    }

    @Test
    fun `should leave the status when an update omits it`() {
        val user = login("val-status-leave")
        val asset = owned(user, "VAL-STATUS-LEAVE")
        patchStatus(user, asset.id, INACTIVE).andExpect(status().isOk)

        patchStatus(user, asset.id, "").andExpect(status().isOk)

        assertThat(storedStatus(asset.id)).isEqualTo(Status.Inactive)
        assertThat(listedIds(user)).isEmpty()
    }

    @Test
    fun `should ignore the skip flag an older client still sends`() {
        val user = login("val-old-client")
        val asset = owned(user, "VAL-OLD-CLIENT")

        patchStatus(user, asset.id, ""","skipValuation":true""").andExpect(status().isOk)

        assertThat(storedStatus(asset.id)).isEqualTo(Status.Active)
        assertThat(listedIds(user)).containsExactly(asset.id)
    }

    @Test
    fun `should create an asset inactive when the input says so and active otherwise`() {
        val user = login("val-status-create")
        val code = "VAL-STATUS-CREATE"
        val asset =
            assetService
                .handle(
                    AssetRequest(
                        mapOf(code to AssetInput.toAccount(USD, code, code, user.id).copy(status = Status.Inactive))
                    )
                ).data
                .getValue(code)
        trn(portfolio(user), asset)
        val default = owned(user, "VAL-STATUS-CREATE-DEFAULT")

        assertThat(storedStatus(asset.id)).isEqualTo(Status.Inactive)
        assertThat(storedStatus(default.id)).isEqualTo(Status.Active)
        assertThat(listedIds(user)).containsExactly(default.id)
    }

    @Test
    fun `should stamp nothing when a confirmed id is an inactive asset`() {
        val user = login("val-inact-confirm")
        val listed = owned(user, "VAL-INACT-CONFIRM-LISTED")
        val inactive = owned(user, "VAL-INACT-CONFIRM-GONE")
        patchStatus(user, inactive.id, INACTIVE).andExpect(status().isOk)

        confirm(user, listOf(listed.id, inactive.id))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value(ValuationService.NOT_LISTED))

        assertThat(storedValuedAt(listed)).isNull()
        assertThat(storedValuedAt(inactive)).isNull()
    }

    @Test
    fun `should not let a user change the status of another user's asset`() {
        val owner = login("val-status-owner")
        val asset = owned(owner, "VAL-STATUS-OWNED")
        val intruder = login("val-status-intruder")

        patchStatus(intruder, asset.id, INACTIVE).andExpect(status().isBadRequest)

        assertThat(storedStatus(asset.id)).isEqualTo(Status.Active)
        assertThat(listedIds(owner)).containsExactly(asset.id)
    }

    @Test
    fun `should not let a user change the status of a public asset`() {
        val user = login("val-status-public")
        val listed = assetRepository.save(Asset(code = "VAL-STATUS-PUB", id = "val-status-pub", market = NASDAQ))

        patchStatus(user, listed.id, INACTIVE).andExpect(status().isBadRequest)

        assertThat(storedStatus(listed.id)).isEqualTo(Status.Active)
    }

    @Test
    fun `should not let another user make an inactive asset active`() {
        val owner = login("val-status-revive-owner")
        val asset = owned(owner, "VAL-STATUS-REVIVE")
        patchStatus(owner, asset.id, INACTIVE).andExpect(status().isOk)
        val intruder = login("val-status-revive-intruder")

        patchStatus(intruder, asset.id, ACTIVE).andExpect(status().isBadRequest)

        assertThat(storedStatus(asset.id)).isEqualTo(Status.Inactive)
    }

    @Test
    fun `should still take a price for an inactive asset`() {
        val user = login("val-inact-price")
        val asset = owned(user, "VAL-INACT-PRICE")
        patchStatus(user, asset.id, INACTIVE).andExpect(status().isOk)
        login("val-inact-price")

        val written = offMarketPrices.record(asset.id, today.minusDays(1), BigDecimal.TEN)

        assertThat(written).isPresent
        assertThat(storedValuedAt(asset)).isEqualTo(today.minusDays(1))
    }

    @Test
    fun `should stamp the price date when the owner writes a price`() {
        val user = login("val-price")
        val asset = owned(user, "VAL-PRICE")
        val priceDate = today.minusDays(4)

        val written = offMarketPrices.record(asset.id, priceDate, BigDecimal.TEN)

        assertThat(written).isPresent
        assertThat(
            written
                .get()
                .asset.market.code
        ).isEqualTo(PrivateMarketDataProvider.ID)
        assertThat(row(valuations(user), asset))
            .containsEntry("valuedAt", priceDate.toString())
            .containsEntry("due", false)
    }

    @Test
    fun `should not stamp when a price write stores nothing`() {
        val user = login("val-price-zero")
        val asset = owned(user, "VAL-PRICE-ZERO")

        offMarketPrices.record(asset.id, today, BigDecimal.ZERO)

        assertThat(storedValuedAt(asset)).isNull()
    }

    @Test
    fun `should never move the valued date backwards`() {
        val user = login("val-backwards")
        val asset = owned(user, "VAL-BACKWARDS")
        confirm(user, listOf(asset.id)).andExpect(status().isOk)

        mockMvc
            .perform(
                post("/prices/write")
                    .with(jwt().jwt(mockAuthConfig.getUserToken(user)))
                    .with(csrf())
                    .content("""{"assetId":"${asset.id}","date":"${today.minusDays(10)}","closePrice":10}""")
                    .contentType(APPLICATION_JSON)
            ).andExpect(status().isOk)

        assertThat(storedValuedAt(asset)).isEqualTo(today)
    }

    private fun missing(user: SystemUser): String =
        mockMvc
            .perform(get(MISSING).with(jwt().jwt(mockAuthConfig.getUserToken(user))))
            .andExpect(status().isOk)
            .andReturn()
            .response.contentAsString

    @Test
    fun `should list held private assets that take an institution and name none, by name`() {
        val other = login("miss-other")
        owned(other, "MISS-OTHER")
        val client = login("miss-client")
        val user = login("miss")
        val account = owned(user, "MISS-ACC", name = "zeta account", currency = NZD)
        val fund = owned(user, "MISS-FUND", AssetCategory.MUTUAL_FUND, name = "Alpha Fund")
        val policy = owned(user, "MISS-POLICY", AssetCategory.POLICY, name = "Middle Policy")
        owned(user, "MISS-RE", AssetCategory.RE, name = "A House")
        owned(user, "MISS-CASH", AssetCategory.CASH, name = "A Cash")
        val own = institutionRepository.save(Institution(name = "Miss Own Bank", owner = user))
        val catalogue = institutionRepository.save(Institution(name = "Miss Shared Bank"))
        owned(user, "MISS-NAMED", name = "A Named", institutionId = own.id)
        owned(user, "MISS-SHARED", name = "A Shared", institutionId = catalogue.id)
        unheld(user, "MISS-UNHELD", name = "A Unheld")
        trn(portfolio(user, "closed", active = false), unheld(user, "MISS-CLOSED", name = "A Closed"))
        trn(managed(client, user), unheld(user, "MISS-MANAGED", name = "A Managed"))
        val gone = owned(user, "MISS-GONE", name = "A Gone")
        patchStatus(user, gone.id, INACTIVE).andExpect(status().isOk)

        val body = missing(user)

        assertThat(JsonPath.read<List<String>>(body, "$.data.assets[*].assetId"))
            .containsExactly(fund.id, policy.id, account.id)
        assertThat(JsonPath.read<Int>(body, "$.data.count")).isEqualTo(3)
        assertThat(JsonPath.read<Map<String, Any>>(body, "$.data.assets[2]"))
            .containsExactlyInAnyOrderEntriesOf(
                mapOf(
                    "assetId" to account.id,
                    "code" to "MISS-ACC",
                    "name" to "zeta account",
                    "category" to AssetCategory.ACCOUNT,
                    "currency" to NZD.code,
                    "country" to "NZ"
                )
            )
    }

    @Test
    fun `should give a null country to an asset missing an institution whose currency names none`() {
        val user = login("miss-country")
        val euro = owned(user, "MISS-CTRY-EUR", currency = EUR, name = "Euro Account")

        assertThat(JsonPath.read<Map<String, Any>>(missing(user), "$.data.assets[0]"))
            .containsEntry("assetId", euro.id)
            .containsEntry("country", null)
    }

    @Test
    fun `should leave the missing institution count to its own endpoint`() {
        val user = login("miss-count")
        owned(user, "MISS-COUNT-ACC")

        assertThat(JsonPath.read<Map<String, Any>>(valuations(user), "$.data"))
            .containsKeys("staleDays", "dueCount", "assets")
            .doesNotContainKey("needsInstitutionCount")
    }

    @Test
    fun `should return 403 when a system token asks for assets missing an institution`() {
        mockMvc
            .perform(get(MISSING).with(jwt().jwt(systemOnlyToken())))
            .andExpect(status().isForbidden)
    }

    @Test
    fun `should return 403 when a system token asks for valuations`() {
        mockMvc
            .perform(get(VALUATIONS).with(jwt().jwt(systemOnlyToken())))
            .andExpect(status().isForbidden)
        mockMvc
            .perform(
                post("$VALUATIONS/confirm")
                    .with(jwt().jwt(systemOnlyToken()))
                    .with(csrf())
                    .content("""{"assetIds":["any"]}""")
                    .contentType(APPLICATION_JSON)
            ).andExpect(status().isForbidden)
    }

    private fun systemOnlyToken(): Jwt =
        Jwt
            .withTokenValue("system-only")
            .header("alg", "none")
            .subject("system-only")
            .claim("scope", "${AuthConstants.APP_NAME} ${AuthConstants.SYSTEM}")
            .expiresAt(Instant.now().plusSeconds(60))
            .build()
}