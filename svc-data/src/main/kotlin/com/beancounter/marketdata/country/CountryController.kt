package com.beancounter.marketdata.country

import com.beancounter.auth.model.AuthConstants
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.registration.UserPreferencesService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Countries for a picker, in display order: the caller's own first, then by continent.
 */
@RestController
@RequestMapping("/countries")
@PreAuthorize(
    "hasAnyAuthority('" + AuthConstants.SCOPE_USER + "', '" + AuthConstants.SCOPE_SYSTEM + "')"
)
class CountryController(
    private val systemUserService: SystemUserService,
    private val userPreferencesService: UserPreferencesService
) {
    /** A service caller has no country of its own, so its list has no own entry. */
    @GetMapping
    fun getCountries(): CountriesResponse {
        val own =
            if (systemUserService.isServiceAccount()) {
                null
            } else {
                val preferences = userPreferencesService.getOrCreate(systemUserService.getOrThrow())
                Countries.ownOf(preferences.countryCode, preferences.baseCurrencyCode)
            }
        return CountriesResponse(Countries.ordered(own))
    }
}