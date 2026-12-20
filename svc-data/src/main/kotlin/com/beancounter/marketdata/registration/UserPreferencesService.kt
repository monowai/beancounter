package com.beancounter.marketdata.registration

import com.beancounter.common.contracts.UserPreferencesRequest
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.UserPreferences
import com.beancounter.marketdata.country.Countries
import com.beancounter.marketdata.currency.CountryOfCurrency
import com.beancounter.marketdata.markets.MarketService
import jakarta.transaction.Transactional
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service

/**
 * Service for managing user preferences.
 */
@Service
@Transactional
class UserPreferencesService(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val marketService: MarketService
) {
    /**
     * Get or create preferences for the given user.
     * Creates default preferences if none exist.
     * Handles race conditions where multiple requests try to create simultaneously.
     */
    fun getOrCreate(owner: SystemUser): UserPreferences =
        userPreferencesRepository.findByOwner(owner).orElseGet {
            try {
                userPreferencesRepository.save(UserPreferences(owner = owner))
            } catch (_: DataIntegrityViolationException) {
                // Race condition - another request created it first, just fetch it
                userPreferencesRepository.findByOwner(owner).orElseThrow {
                    IllegalStateException("Failed to get or create preferences for ${owner.id}")
                }
            }
        }

    /**
     * Update user preferences.
     * Only non-null fields in the request will be updated.
     */
    fun update(
        owner: SystemUser,
        request: UserPreferencesRequest
    ): UserPreferences {
        val preferences = getOrCreate(owner)
        applyDisplay(preferences, request)
        applyPersonal(preferences, request)
        return userPreferencesRepository.save(preferences)
    }

    /**
     * The country the user lives in: the one they stored, else the one their base currency
     * names, else null. The stored code was validated when it was saved.
     */
    fun countryOf(preferences: UserPreferences): String? =
        preferences.countryCode ?: CountryOfCurrency.of(preferences.baseCurrencyCode)

    private fun applyDisplay(
        preferences: UserPreferences,
        request: UserPreferencesRequest
    ) {
        request.defaultHoldingsView?.let { preferences.defaultHoldingsView = it }
        request.defaultValueIn?.let { preferences.defaultValueIn = it }
        request.defaultGroupBy?.let { preferences.defaultGroupBy = it }
        request.baseCurrencyCode?.let { preferences.baseCurrencyCode = it }
        request.reportingCurrencyCode?.let { preferences.reportingCurrencyCode = it }
        request.showWeightedIrr?.let { preferences.showWeightedIrr = it }
        request.enableTwr?.let { preferences.enableTwr = it }
        request.milestoneMode?.let { preferences.milestoneMode = it }
        request.autoSettle?.let { preferences.autoSettle = it }
        request.defaultMarket?.let { preferences.defaultMarket = knownMarket(it) }
        request.valuationStaleDays?.let { preferences.valuationStaleDays = staleDaysInRange(it) }
    }

    /** A stale window the valuation list can use. Anything outside the range is a bad request. */
    private fun staleDaysInRange(days: Int): Int {
        require(days in VALUATION_STALE_DAYS) {
            "valuationStaleDays must be between ${VALUATION_STALE_DAYS.first} and ${VALUATION_STALE_DAYS.last}"
        }
        return days
    }

    /**
     * The canonical code of a market the system knows, so the UI never opens on a
     * market that does not resolve. An unknown code is a bad request.
     */
    private fun knownMarket(code: String): String {
        val trimmed = code.trim()
        require(marketService.getMarketOrNull(trimmed) != null) { "Unknown market: $trimmed" }
        return marketService.canonical(trimmed).code
    }

    private fun applyPersonal(
        preferences: UserPreferences,
        request: UserPreferencesRequest
    ) {
        request.preferredName?.let { preferences.preferredName = it }
        request.yearOfBirth?.let { preferences.yearOfBirth = it }
        request.monthOfBirth?.let { preferences.monthOfBirth = it }
        request.targetIndependenceAge?.let { preferences.targetIndependenceAge = it }
        request.lifeExpectancy?.let { preferences.lifeExpectancy = it }
        request.defaultPayslipPortfolioId?.let { preferences.defaultPayslipPortfolioId = it }
        request.defaultPayslipCashAssetId?.let { preferences.defaultPayslipCashAssetId = it }
        request.countryCode?.let { preferences.countryCode = countryOrClear(it) }
    }

    /** Blank clears the country; anything else must be an ISO 3166 alpha-2 code, stored upper case. */
    private fun countryOrClear(code: String): String? {
        if (code.isBlank()) return null
        return requireNotNull(Countries.isoCountry(code)) {
            "countryCode must be an ISO 3166 two-letter code"
        }
    }

    private companion object {
        // From a day to a year: the windows a user may pick for revaluing their own assets.
        val VALUATION_STALE_DAYS = 1..365
    }
}