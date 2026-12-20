package com.beancounter.marketdata.country

import com.beancounter.common.contracts.Payload

/**
 * A country as a picker shows it. [own] marks the caller's own country, listed once and first.
 */
data class Country(
    val code: String,
    val name: String,
    val continent: String,
    val own: Boolean = false
)

/** Every country in display order; the client groups adjacent items by continent. */
data class CountriesResponse(
    override val data: List<Country>
) : Payload<List<Country>>