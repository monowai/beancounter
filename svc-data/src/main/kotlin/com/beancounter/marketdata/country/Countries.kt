package com.beancounter.marketdata.country

import com.beancounter.marketdata.currency.Continents
import com.beancounter.marketdata.currency.CountryOfCurrency
import java.text.Collator
import java.util.Locale

/**
 * The order a country picker shows: the caller's own country first, then every other
 * country grouped by continent A-Z, and A-Z by English name within a continent.
 */
object Countries {
    // English collation, so "Åland Islands" sorts with the A's and not after Z.
    private val byName: Collator = Collator.getInstance(Locale.ENGLISH)

    private val all: List<Country> =
        Locale
            .getISOCountries()
            .map { code ->
                Country(
                    code = code,
                    name = Locale.of("", code).getDisplayCountry(Locale.ENGLISH),
                    continent = Continents.of(code) ?: error("No continent for $code")
                )
            }.sortedWith(
                compareBy<Country> { Continents.ORDER.indexOf(it.continent) }.thenComparing(Country::name, byName)
            )

    /** Every country, [own] (an ISO code, or null for none) first and not repeated. */
    fun ordered(own: String?): List<Country> {
        val first = all.find { it.code == own }?.copy(own = true) ?: return all
        return listOf(first) + all.filter { it.code != first.code }
    }

    /** The stored [countryCode] when it is a country, else the country [baseCurrencyCode] names. */
    fun ownOf(
        countryCode: String?,
        baseCurrencyCode: String
    ): String? = CountryOfCurrency.isoCountry(countryCode) ?: CountryOfCurrency.of(baseCurrencyCode)
}