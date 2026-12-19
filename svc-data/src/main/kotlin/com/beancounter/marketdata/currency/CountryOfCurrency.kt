package com.beancounter.marketdata.currency

import com.beancounter.common.model.Asset
import java.util.Locale

/**
 * The country a currency names, for the currencies that name exactly one. EUR and any
 * currency not listed are ambiguous: they name no country, so nothing is inferred from them.
 *
 * V66__institution_country.sql carries the same list to backfill institutions;
 * CountryOfCurrencyTest fails when the two disagree.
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

    private val isoCountries: Set<String> = Locale.getISOCountries().toSet()

    /** The one country [currencyCode] names, or null when it names none or several. */
    fun of(currencyCode: String): String? = byCurrency[currencyCode.uppercase()]

    /** The one country an asset's currency names: its accounting type's, else its market's. */
    fun of(asset: Asset): String? = of((asset.accountingType?.currency ?: asset.market.currency).code)

    /** [code] trimmed and upper-cased when it is an ISO 3166 alpha-2 country, else null. */
    fun isoCountry(code: String?): String? = code?.trim()?.uppercase()?.takeIf { it in isoCountries }
}