package com.beancounter.marketdata.currency

/**
 * The country a currency names, for the currencies that name exactly one. EUR and any
 * currency not listed are ambiguous: they name no country, so nothing is inferred from them.
 *
 * V66__institution_country.sql backfilled institutions from this list as it stood then.
 * The list may grow; CountryOfCurrencyTest fails if it drops or changes a V66 pair.
 */
object CountryOfCurrency {
    val byCurrency: Map<String, String> =
        mapOf(
            "SGD" to "SG",
            "NZD" to "NZ",
            "AUD" to "AU",
            "USD" to "US",
            "GBP" to "GB",
            "HKD" to "HK",
            "JPY" to "JP",
            "CAD" to "CA",
            "CHF" to "CH",
            "MYR" to "MY",
            "CNY" to "CN",
            "INR" to "IN",
            "THB" to "TH",
            "IDR" to "ID",
            "PHP" to "PH",
            "KRW" to "KR",
            "TWD" to "TW",
            "ZAR" to "ZA",
            "SEK" to "SE",
            "NOK" to "NO",
            "DKK" to "DK"
        )

    /** The one country [currencyCode] names, or null when it names none or several. */
    fun of(currencyCode: String): String? = byCurrency[currencyCode.uppercase()]
}