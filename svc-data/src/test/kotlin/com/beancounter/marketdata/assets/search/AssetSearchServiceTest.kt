package com.beancounter.marketdata.assets.search

import com.beancounter.auth.AuthUtilService
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.PRIVATE
import com.beancounter.marketdata.Constants.Companion.PRIVATE_MARKET
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.providers.alpha.AlphaGateway
import com.beancounter.marketdata.registration.SystemUserRegistration
import com.beancounter.marketdata.registration.SystemUserService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean

/**
 * Tests for AssetSearchService private asset search.
 * Verifies that PRIVATE market search matches on both code and name.
 */
@SpringMvcDbTest
class AssetSearchServiceTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var alphaGateway: AlphaGateway

    @Autowired
    private lateinit var authUtilService: AuthUtilService

    @Autowired
    private lateinit var systemUserService: SystemUserService

    @Autowired
    private lateinit var systemUserRegistration: SystemUserRegistration

    @Autowired
    private lateinit var assetSearchService: AssetSearchService

    @Autowired
    private lateinit var assetRepository: AssetRepository

    private lateinit var user: SystemUser

    @BeforeEach
    fun setUp() {
        val testUser = SystemUser(email = "search-test@test.com", auth0 = "auth0-search-test")
        authUtilService.authenticate(testUser, AuthUtilService.AuthProvider.AUTH0)
        systemUserRegistration.register()
        user = systemUserService.getActiveUser()!!
    }

    @Test
    fun `a whole-code search finds a one-letter code that type-ahead search ignores`() {
        val nasdaq = Market("NASDAQ", currencyId = "USD")
        assetRepository.save(
            Asset(id = "one-letter-f", code = "F", name = "Ford Motor Co", market = nasdaq, marketCode = "NASDAQ")
        )

        whenever(alphaGateway.search(any(), any())).thenReturn("""{"bestMatches": []}""")

        assertThat(assetSearchService.search("F", "NASDAQ").data).isEmpty()
        assertThat(assetSearchService.search("F", "NASDAQ", minLength = 1).data.map { it.symbol }).contains("F")
        assertThat(assetSearchService.search(" ", "NASDAQ", minLength = 1).data).isEmpty()
        assertThat(assetSearchService.search(" F ", "NASDAQ", minLength = 1).data.map { it.symbol }).contains("F")
    }

    @Test
    fun `search PRIVATE finds assets by code`() {
        createPrivateAsset("MY-PROP", "My Investment Property")

        val results = assetSearchService.search("MY-PROP", PRIVATE)

        assertThat(results.data).isNotEmpty
        assertThat(results.data.first().symbol).isEqualTo("MY-PROP")
    }

    @Test
    fun `search PRIVATE finds assets by name`() {
        createPrivateAsset("MY-PROP", "My Investment Property")

        val results = assetSearchService.search("Investment", PRIVATE)

        assertThat(results.data).isNotEmpty
        assertThat(results.data.first().name).isEqualTo("My Investment Property")
    }

    @Test
    fun `search PRIVATE does not return other users assets`() {
        createPrivateAsset("SECRET", "Other User Asset")

        // Switch to a different user
        val otherUser = SystemUser(email = "other@test.com", auth0 = "auth0-other")
        authUtilService.authenticate(otherUser, AuthUtilService.AuthProvider.AUTH0)
        systemUserRegistration.register()

        val results = assetSearchService.search("SECRET", PRIVATE)

        assertThat(results.data).isEmpty()
    }

    @Test
    fun `dotted public tickers preserve their full code through local search`() {
        // Regression: BRK.B (Berkshire Hathaway class B) reported as "B" because the
        // dot-strip used for `{userId}.{CODE}` private assets was firing for every asset,
        // not just PRIVATE-market ones.
        val nasdaq = Market("NASDAQ", currencyId = "USD")
        assetRepository.save(
            Asset(
                id = "brk-b",
                code = "BRK.B",
                name = "Berkshire Hathaway Inc Class B",
                market = nasdaq,
                marketCode = "NASDAQ",
                category = "Equity"
            )
        )

        val results = assetSearchService.search("BRK.B", null)

        assertThat(results.data).isNotEmpty
        assertThat(results.data.first().symbol).isEqualTo("BRK.B")
    }

    @Test
    fun `search handles asset with null priceSymbol resolving currency from market`() {
        // market is @Transient so JPA won't populate it on read.
        // When priceSymbol is also null, currency should be resolved via MarketService.
        val market = PRIVATE_MARKET
        assetRepository.save(
            Asset(
                id = "local-nps-test",
                code = "${user.id}.NOPRICE",
                name = "No PriceSymbol Asset",
                market = market,
                marketCode = PRIVATE,
                priceSymbol = null,
                category = "Equity",
                systemUser = user
            )
        )

        // Null market searches local DB
        val results = assetSearchService.search("NOPRICE", null)

        assertThat(results.data).isNotEmpty
        assertThat(results.data.first().symbol).isEqualTo("NOPRICE")
    }

    private fun createPrivateAsset(
        code: String,
        name: String
    ) {
        val privateMarket = PRIVATE_MARKET
        assetRepository.save(
            Asset(
                id = "pvt-${code.lowercase()}",
                code = "${user.id}.$code",
                name = name,
                market = privateMarket,
                marketCode = PRIVATE,
                category = "RE",
                systemUser = user
            )
        )
    }
}