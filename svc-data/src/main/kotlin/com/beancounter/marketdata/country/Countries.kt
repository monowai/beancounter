package com.beancounter.marketdata.country

import java.text.Collator
import java.util.Locale

/**
 * The ISO 3166 countries, the one source both for validating a country code and for the
 * picker. The picker shows the caller's own country first, then every other country grouped
 * by continent A-Z. Within a continent its key markets come first in rank order, then the
 * rest A-Z by English name. A code on no continent (Antarctica) is never listed.
 */
object Countries {
    private const val UNRANKED = Int.MAX_VALUE

    private val iso: Set<String> = Locale.getISOCountries().toSet()

    // English collation, so "Åland Islands" sorts with the A's and not after Z.
    private val byName: Collator = Collator.getInstance(Locale.ENGLISH)

    private val all: List<Country> =
        iso
            .mapNotNull { code ->
                Continents.of(code)?.let { continent ->
                    Country(
                        code = code,
                        name = Locale.of("", code).getDisplayCountry(Locale.ENGLISH),
                        continent = continent,
                        sortOrder = Continents.sortOrder(code)
                    )
                }
            }.sortedWith(
                compareBy<Country>({ it.continent }, { it.sortOrder ?: UNRANKED })
                    .thenComparing(Country::name, byName)
            )

    /** [code] trimmed and upper-cased when it is an ISO 3166 alpha-2 country, else null. */
    fun isoCountry(code: String?): String? = code?.trim()?.uppercase()?.takeIf { it in iso }

    /** Every country, [own] (an ISO code, or null for none) first and not repeated. */
    fun ordered(own: String?): List<Country> {
        val first = all.find { it.code == own }?.copy(own = true) ?: return all
        return listOf(first) + all.filter { it.code != first.code }
    }
}