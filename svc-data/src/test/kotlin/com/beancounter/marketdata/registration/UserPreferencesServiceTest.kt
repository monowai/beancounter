package com.beancounter.marketdata.registration

import com.beancounter.auth.AuthUtilService
import com.beancounter.common.contracts.UserPreferencesRequest
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.HoldingsView
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.UserPreferences
import com.beancounter.common.model.ValueInPreference
import com.beancounter.marketdata.SpringMvcDbTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean

/**
 * Verify user preferences service functionality.
 */
@SpringMvcDbTest
class UserPreferencesServiceTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    lateinit var userPreferencesService: UserPreferencesService

    @Autowired
    lateinit var userPreferencesRepository: UserPreferencesRepository

    @Autowired
    lateinit var systemUserService: SystemUserService

    @Autowired
    lateinit var systemUserRegistration: SystemUserRegistration

    @Autowired
    lateinit var authUtilService: AuthUtilService

    private val defaultView = HoldingsView.CARDS

    @Test
    fun `should create default preferences for new user with no existing preferences`() {
        val user = createAndAuthenticateUser("prefs-test-1@email.com")

        // Verify no preferences exist for this user
        assertThat(userPreferencesRepository.findByOwner(user)).isEmpty

        // Call getOrCreate - should create defaults
        val preferences = userPreferencesService.getOrCreate(user)

        // Verify defaults are set correctly
        assertThat(preferences)
            .isNotNull
            .hasFieldOrPropertyWithValue("preferredName", null)
            .hasFieldOrPropertyWithValue("defaultHoldingsView", defaultView)
            .hasFieldOrPropertyWithValue("defaultValueIn", ValueInPreference.PORTFOLIO)
            .hasFieldOrPropertyWithValue("defaultGroupBy", GroupByPreference.ASSET_CLASS)
            .hasFieldOrPropertyWithValue("baseCurrencyCode", "USD")
            .hasFieldOrPropertyWithValue("showWeightedIrr", true)
            .hasFieldOrPropertyWithValue("enableTwr", false)
            .hasFieldOrPropertyWithValue("autoSettle", true)
        assertThat(preferences.owner.id).isEqualTo(user.id)

        // Verify preferences are now persisted
        assertThat(userPreferencesRepository.findByOwner(user)).isPresent
    }

    @Test
    fun `should return existing preferences on second call`() {
        val user = createAndAuthenticateUser("prefs-test-2@email.com")

        val preferences1 = userPreferencesService.getOrCreate(user)
        val preferences2 = userPreferencesService.getOrCreate(user)

        assertThat(preferences1.id).isEqualTo(preferences2.id)
    }

    @Test
    fun `should update holdings view preference`() {
        val user = createAndAuthenticateUser("prefs-test-3@email.com")

        val request = UserPreferencesRequest(defaultHoldingsView = HoldingsView.TABLE)
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.defaultHoldingsView).isEqualTo(HoldingsView.TABLE)
        assertThat(updated.baseCurrencyCode).isEqualTo("USD") // unchanged
    }

    @Test
    fun `should update base currency preference`() {
        val user = createAndAuthenticateUser("prefs-test-4@email.com")

        val request = UserPreferencesRequest(baseCurrencyCode = "SGD")
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.baseCurrencyCode).isEqualTo("SGD")
        assertThat(updated.defaultHoldingsView).isEqualTo(defaultView) // unchanged
    }

    @Test
    fun `should update both preferences at once`() {
        val user = createAndAuthenticateUser("prefs-test-5@email.com")

        val request =
            UserPreferencesRequest(
                defaultHoldingsView = HoldingsView.HEATMAP,
                baseCurrencyCode = "EUR"
            )
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.defaultHoldingsView).isEqualTo(HoldingsView.HEATMAP)
        assertThat(updated.baseCurrencyCode).isEqualTo("EUR")
    }

    @Test
    fun `should update preferred name`() {
        val user = createAndAuthenticateUser("prefs-test-7@email.com")

        val request = UserPreferencesRequest(preferredName = "Mike")
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.preferredName).isEqualTo("Mike")
        assertThat(updated.defaultHoldingsView).isEqualTo(defaultView) // unchanged
        assertThat(updated.baseCurrencyCode).isEqualTo("USD") // unchanged
    }

    @Test
    fun `should update autoSettle preference`() {
        val user = createAndAuthenticateUser("prefs-test-autosettle@email.com")

        val updated =
            userPreferencesService.update(
                user,
                UserPreferencesRequest(autoSettle = false)
            )

        assertThat(updated.autoSettle).isFalse()

        val reEnabled =
            userPreferencesService.update(
                user,
                UserPreferencesRequest(autoSettle = true)
            )
        assertThat(reEnabled.autoSettle).isTrue()
    }

    @Test
    fun `should handle partial updates with null values`() {
        val user = createAndAuthenticateUser("prefs-test-6@email.com")

        // First set some values
        userPreferencesService.update(
            user,
            UserPreferencesRequest(
                defaultHoldingsView = HoldingsView.ALLOCATION,
                baseCurrencyCode = "GBP"
            )
        )

        // Now update only one field
        val request = UserPreferencesRequest(baseCurrencyCode = "JPY")
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.defaultHoldingsView).isEqualTo(HoldingsView.ALLOCATION) // unchanged
        assertThat(updated.baseCurrencyCode).isEqualTo("JPY")
    }

    @Test
    fun `should update defaultValueIn preference`() {
        val user = createAndAuthenticateUser("prefs-test-8@email.com")

        val request = UserPreferencesRequest(defaultValueIn = ValueInPreference.BASE)
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.defaultValueIn).isEqualTo(ValueInPreference.BASE)
        assertThat(updated.defaultGroupBy).isEqualTo(GroupByPreference.ASSET_CLASS) // unchanged
    }

    @Test
    fun `should update defaultGroupBy preference`() {
        val user = createAndAuthenticateUser("prefs-test-9@email.com")

        val request = UserPreferencesRequest(defaultGroupBy = GroupByPreference.SECTOR)
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.defaultGroupBy).isEqualTo(GroupByPreference.SECTOR)
        assertThat(updated.defaultValueIn).isEqualTo(ValueInPreference.PORTFOLIO) // unchanged
    }

    @Test
    fun `should update all preferences at once`() {
        val user = createAndAuthenticateUser("prefs-test-10@email.com")

        val request =
            UserPreferencesRequest(
                preferredName = "Test User",
                defaultHoldingsView = HoldingsView.TABLE,
                defaultValueIn = ValueInPreference.TRADE,
                defaultGroupBy = GroupByPreference.MARKET_CURRENCY,
                baseCurrencyCode = "NZD"
            )
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.preferredName).isEqualTo("Test User")
        assertThat(updated.defaultHoldingsView).isEqualTo(HoldingsView.TABLE)
        assertThat(updated.defaultValueIn).isEqualTo(ValueInPreference.TRADE)
        assertThat(updated.defaultGroupBy).isEqualTo(GroupByPreference.MARKET_CURRENCY)
        assertThat(updated.baseCurrencyCode).isEqualTo("NZD")
    }

    @Test
    fun `should preserve existing preferences when updating only new fields`() {
        val user = createAndAuthenticateUser("prefs-test-11@email.com")

        // First set legacy preferences
        userPreferencesService.update(
            user,
            UserPreferencesRequest(
                defaultHoldingsView = HoldingsView.HEATMAP,
                baseCurrencyCode = "AUD"
            )
        )

        // Now update only new fields
        val request =
            UserPreferencesRequest(
                defaultValueIn = ValueInPreference.BASE,
                defaultGroupBy = GroupByPreference.MARKET
            )
        val updated = userPreferencesService.update(user, request)

        // Legacy preferences unchanged
        assertThat(updated.defaultHoldingsView).isEqualTo(HoldingsView.HEATMAP)
        assertThat(updated.baseCurrencyCode).isEqualTo("AUD")
        // New preferences updated
        assertThat(updated.defaultValueIn).isEqualTo(ValueInPreference.BASE)
        assertThat(updated.defaultGroupBy).isEqualTo(GroupByPreference.MARKET)
    }

    @Test
    fun `should update showWeightedIrr preference`() {
        val user = createAndAuthenticateUser("prefs-test-12@email.com")

        // Default should be true
        val initial = userPreferencesService.getOrCreate(user)
        assertThat(initial.showWeightedIrr).isTrue()

        // Update to false
        val request = UserPreferencesRequest(showWeightedIrr = false)
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.showWeightedIrr).isFalse()
        // Other preferences unchanged
        assertThat(updated.defaultHoldingsView).isEqualTo(defaultView)
    }

    @Test
    fun `should update enableTwr preference`() {
        val user = createAndAuthenticateUser("prefs-test-13@email.com")

        // Default should be false
        val initial = userPreferencesService.getOrCreate(user)
        assertThat(initial.enableTwr).isFalse()

        // Update to true
        val request = UserPreferencesRequest(enableTwr = true)
        val updated = userPreferencesService.update(user, request)

        assertThat(updated.enableTwr).isTrue()
        // Other preferences unchanged
        assertThat(updated.defaultHoldingsView).isEqualTo(defaultView)
    }

    @Test
    fun `should persist demographic fields and surface them on subsequent reads`() {
        val user = createAndAuthenticateUser("prefs-test-demographics@email.com")

        // Default: all three demographic fields null
        val initial = userPreferencesService.getOrCreate(user)
        assertThat(initial.yearOfBirth).isNull()
        assertThat(initial.monthOfBirth).isNull()
        assertThat(initial.targetIndependenceAge).isNull()
        assertThat(initial.lifeExpectancy).isNull()

        // Onboarding writes all four — including targetIndependenceAge which
        // didn't exist on the entity before. Without that field, the wizard's
        // target age (the only place it's collected) had nowhere to land,
        // and svc-retire's /settings GET fell back to its defaults.
        val updated =
            userPreferencesService.update(
                user,
                UserPreferencesRequest(
                    yearOfBirth = 1981,
                    monthOfBirth = 1,
                    targetIndependenceAge = 60,
                    lifeExpectancy = 90
                )
            )

        assertThat(updated.yearOfBirth).isEqualTo(1981)
        assertThat(updated.monthOfBirth).isEqualTo(1)
        assertThat(updated.targetIndependenceAge).isEqualTo(60)
        assertThat(updated.lifeExpectancy).isEqualTo(90)

        // Re-reading goes through the persisted store, not the in-memory
        // return value of update() — guards against the entity field
        // being added but the column missing.
        val reread = userPreferencesService.getOrCreate(user)
        assertThat(reread.targetIndependenceAge).isEqualTo(60)
    }

    @Test
    fun `should persist payslip default portfolio and cash asset and surface them on subsequent reads`() {
        val user = createAndAuthenticateUser("prefs-test-payslip@email.com")

        // Default: both payslip preference fields null
        val initial = userPreferencesService.getOrCreate(user)
        assertThat(initial.defaultPayslipPortfolioId).isNull()
        assertThat(initial.defaultPayslipCashAssetId).isNull()

        val updated =
            userPreferencesService.update(
                user,
                UserPreferencesRequest(
                    defaultPayslipPortfolioId = "portfolio-123",
                    defaultPayslipCashAssetId = "asset-456"
                )
            )

        assertThat(updated.defaultPayslipPortfolioId).isEqualTo("portfolio-123")
        assertThat(updated.defaultPayslipCashAssetId).isEqualTo("asset-456")
        // Other preferences unchanged
        assertThat(updated.defaultHoldingsView).isEqualTo(defaultView)

        // Re-reading goes through the persisted store, not the in-memory
        // return value of update() — guards against the entity field
        // being added but the column missing.
        val reread = userPreferencesService.getOrCreate(user)
        assertThat(reread.defaultPayslipPortfolioId).isEqualTo("portfolio-123")
        assertThat(reread.defaultPayslipCashAssetId).isEqualTo("asset-456")
    }

    @Test
    fun `should default market to US and persist a chosen market on subsequent reads`() {
        val user = createAndAuthenticateUser("prefs-test-market@email.com")

        assertThat(userPreferencesService.getOrCreate(user).defaultMarket).isEqualTo("US")

        val updated = userPreferencesService.update(user, UserPreferencesRequest(defaultMarket = "ASX"))
        assertThat(updated.defaultMarket).isEqualTo("ASX")
        assertThat(updated.defaultHoldingsView).isEqualTo(defaultView)

        // Re-read from the store: guards against the field without its column.
        assertThat(userPreferencesService.getOrCreate(user).defaultMarket).isEqualTo("ASX")
    }

    @Test
    fun `should store the canonical code of a known market given in any case`() {
        val user = createAndAuthenticateUser("prefs-test-market-case@email.com")

        val updated = userPreferencesService.update(user, UserPreferencesRequest(defaultMarket = " asx "))

        assertThat(updated.defaultMarket).isEqualTo("ASX")
    }

    @Test
    fun `should reject an unknown default market and keep the stored one`() {
        val user = createAndAuthenticateUser("prefs-test-market-unknown@email.com")

        assertThatThrownBy {
            userPreferencesService.update(user, UserPreferencesRequest(defaultMarket = "NOT-A-MARKET"))
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThat(userPreferencesService.getOrCreate(user).defaultMarket).isEqualTo("US")
    }

    @Test
    fun `should store a valuation stale window at either end of its range`() {
        val user = createAndAuthenticateUser("prefs-stale-range@email.com")

        val shortest = userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = 1))
        assertThat(shortest.valuationStaleDays).isEqualTo(1)
        val longest = userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = 365))
        assertThat(longest.valuationStaleDays).isEqualTo(365)
    }

    @Test
    fun `should reject a valuation stale window outside its range`() {
        val user = createAndAuthenticateUser("prefs-stale-bad@email.com")
        userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = 45))

        assertThatThrownBy { userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = 0)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = 366)) }
            .isInstanceOf(IllegalArgumentException::class.java)

        assertThat(userPreferencesService.getOrCreate(user).valuationStaleDays).isEqualTo(45)
    }

    @Test
    fun `should leave the valuation stale window when a request omits it`() {
        val user = createAndAuthenticateUser("prefs-stale-leave@email.com")
        assertThat(userPreferencesService.getOrCreate(user).valuationStaleDays).isNull()
        userPreferencesService.update(user, UserPreferencesRequest(valuationStaleDays = 14))

        val updated = userPreferencesService.update(user, UserPreferencesRequest(preferredName = "Sam"))

        assertThat(updated.valuationStaleDays).isEqualTo(14)
    }

    @Test
    fun `should store the country upper-cased and read it back from the store`() {
        val user = createAndAuthenticateUser("prefs-country-save@email.com")
        assertThat(userPreferencesService.getOrCreate(user).countryCode).isNull()

        val updated = userPreferencesService.update(user, UserPreferencesRequest(countryCode = " sg "))

        assertThat(updated.countryCode).isEqualTo("SG")
        assertThat(userPreferencesService.getOrCreate(user).countryCode).isEqualTo("SG")
    }

    @Test
    fun `should reject a country that is not an ISO code and keep the stored one`() {
        val user = createAndAuthenticateUser("prefs-country-bad@email.com")
        userPreferencesService.update(user, UserPreferencesRequest(countryCode = "NZ"))

        assertThatThrownBy { userPreferencesService.update(user, UserPreferencesRequest(countryCode = "XX")) }
            .isInstanceOf(IllegalArgumentException::class.java)

        assertThat(userPreferencesService.getOrCreate(user).countryCode).isEqualTo("NZ")
    }

    @Test
    fun `should leave the country when a request omits it and clear it when blank`() {
        val user = createAndAuthenticateUser("prefs-country-clear@email.com")
        userPreferencesService.update(user, UserPreferencesRequest(countryCode = "GB"))

        val omitted = userPreferencesService.update(user, UserPreferencesRequest(preferredName = "Sam"))
        assertThat(omitted.countryCode).isEqualTo("GB")

        userPreferencesService.update(user, UserPreferencesRequest(countryCode = " "))
        assertThat(userPreferencesService.getOrCreate(user).countryCode).isNull()
    }

    @Test
    fun `should take the stored country before the base currency's`() {
        val owner = SystemUser(email = "prefs-country-of@email.com")

        assertThat(
            userPreferencesService.countryOf(
                UserPreferences(owner = owner, countryCode = "NZ", baseCurrencyCode = "SGD")
            )
        ).isEqualTo("NZ")
        assertThat(userPreferencesService.countryOf(UserPreferences(owner = owner, baseCurrencyCode = "SGD")))
            .isEqualTo("SG")
        assertThat(userPreferencesService.countryOf(UserPreferences(owner = owner, baseCurrencyCode = "EUR"))).isNull()
    }

    private fun createAndAuthenticateUser(email: String): SystemUser {
        val user = SystemUser(email = email, auth0 = "auth0-$email")
        authUtilService.authenticate(user, AuthUtilService.AuthProvider.AUTH0)
        systemUserRegistration.register()
        return systemUserService.getActiveUser()!!
    }
}