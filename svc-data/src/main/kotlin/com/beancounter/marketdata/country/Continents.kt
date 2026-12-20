package com.beancounter.marketdata.country

/**
 * The continent each ISO 3166 country is on, by the UN geoscheme (M49) folded into six
 * continents: Oceania holds Australia, New Zealand and the Pacific; North America holds
 * Central America and the Caribbean; Asia holds the Middle East. Antarctica (AQ) is on none:
 * no one lives or invests there, so a picker never lists it. ContinentsTest fails if any
 * other code the JDK knows is missing.
 *
 * The ranked lists are the custom sort order within a continent: its key markets by weight
 * as a financial market (exchange size, financial centre, investor relevance), not
 * population or GDP. Unranked countries follow A-Z.
 */
object Continents {
    private const val AFRICA = "Africa"
    private const val ASIA = "Asia"
    private const val EUROPE = "Europe"
    private const val NORTH_AMERICA = "North America"
    private const val OCEANIA = "Oceania"
    private const val SOUTH_AMERICA = "South America"

    private val countries: Map<String, List<String>> =
        mapOf(
            AFRICA to
                listOf(
                    "AO",
                    "BF",
                    "BI",
                    "BJ",
                    "BW",
                    "CD",
                    "CF",
                    "CG",
                    "CI",
                    "CM",
                    "CV",
                    "DJ",
                    "DZ",
                    // Egypt: UN Northern Africa, though Sinai is in Asia.
                    "EG",
                    "EH",
                    "ER",
                    "ET",
                    "GA",
                    "GH",
                    "GM",
                    "GN",
                    "GQ",
                    "GW",
                    "KE",
                    "KM",
                    "LR",
                    "LS",
                    "LY",
                    "MA",
                    "MG",
                    "ML",
                    "MR",
                    "MU",
                    "MW",
                    "MZ",
                    "NA",
                    "NE",
                    "NG",
                    "RE",
                    "RW",
                    "SC",
                    "SD",
                    "SH",
                    "SL",
                    "SN",
                    "SO",
                    "SS",
                    "ST",
                    "SZ",
                    "TD",
                    "TG",
                    "TN",
                    "TZ",
                    "UG",
                    "YT",
                    "ZA",
                    "ZM",
                    "ZW",
                    // British Indian Ocean Territory: UN Eastern Africa.
                    "IO",
                    // French Southern Territories: UN Eastern Africa, not Antarctica.
                    "TF"
                ),
            ASIA to
                listOf(
                    "AE",
                    "AF",
                    "BD",
                    "BH",
                    "BN",
                    "BT",
                    "CN",
                    "HK",
                    "ID",
                    "IL",
                    "IN",
                    "IQ",
                    "IR",
                    "JO",
                    "JP",
                    "KG",
                    "KH",
                    "KP",
                    "KR",
                    "KW",
                    "KZ",
                    "LA",
                    "LB",
                    "LK",
                    "MM",
                    "MN",
                    "MO",
                    "MV",
                    "MY",
                    "NP",
                    "OM",
                    "PH",
                    "PK",
                    "PS",
                    "QA",
                    "SA",
                    "SG",
                    "SY",
                    "TH",
                    "TJ",
                    "TL",
                    "TM",
                    "TW",
                    "UZ",
                    "VN",
                    "YE",
                    // The Caucasus: UN Western Asia.
                    "AM",
                    "AZ",
                    "GE",
                    // Cyprus: UN Western Asia, though an EU member.
                    "CY",
                    // Türkiye: UN Western Asia, though Thrace is in Europe.
                    "TR"
                ),
            EUROPE to
                listOf(
                    "AD",
                    "AL",
                    "AT",
                    "AX",
                    "BA",
                    "BE",
                    "BG",
                    "BY",
                    "CH",
                    "CZ",
                    "DE",
                    "DK",
                    "EE",
                    "ES",
                    "FI",
                    "FO",
                    "FR",
                    "GB",
                    "GG",
                    "GI",
                    "GR",
                    "HR",
                    "HU",
                    "IE",
                    "IM",
                    "IS",
                    "IT",
                    "JE",
                    "LI",
                    "LT",
                    "LU",
                    "LV",
                    "MC",
                    "MD",
                    "ME",
                    "MK",
                    "MT",
                    "NL",
                    "NO",
                    "PL",
                    "PT",
                    "RO",
                    "RS",
                    "SE",
                    "SI",
                    "SJ",
                    "SK",
                    "SM",
                    "UA",
                    "VA",
                    // Russia: UN Eastern Europe, though most of it is in Asia.
                    "RU"
                ),
            NORTH_AMERICA to
                listOf(
                    "AG",
                    "AI",
                    "AW",
                    "BB",
                    "BL",
                    "BQ",
                    "BS",
                    "BZ",
                    "CA",
                    "CR",
                    "CU",
                    "CW",
                    "DM",
                    "DO",
                    "GD",
                    "GP",
                    "GT",
                    "HN",
                    "HT",
                    "JM",
                    "KN",
                    "KY",
                    "LC",
                    "MF",
                    "MQ",
                    "MS",
                    "MX",
                    "NI",
                    "PA",
                    "PM",
                    "PR",
                    "SV",
                    "SX",
                    "TC",
                    "TT",
                    "US",
                    "VC",
                    "VG",
                    "VI",
                    // Bermuda and Greenland: UN Northern America; Greenland though Danish.
                    "BM",
                    "GL"
                ),
            OCEANIA to
                listOf(
                    "AS",
                    "AU",
                    "CK",
                    "FJ",
                    "FM",
                    "GU",
                    "KI",
                    "MH",
                    "MP",
                    "NC",
                    "NF",
                    "NR",
                    "NU",
                    "NZ",
                    "PF",
                    "PG",
                    "PN",
                    "PW",
                    "SB",
                    "TK",
                    "TO",
                    "TV",
                    "VU",
                    "WF",
                    "WS",
                    // Christmas and Cocos Islands: UN Australia and New Zealand, in the Indian Ocean.
                    "CC",
                    "CX",
                    // Heard and McDonald Islands: UN Australia and New Zealand, not Antarctica.
                    "HM",
                    // U.S. Outlying Islands: UN Micronesia, though a few lie in the Caribbean.
                    "UM"
                ),
            SOUTH_AMERICA to
                listOf(
                    "AR",
                    "BO",
                    "BR",
                    "CL",
                    "CO",
                    "EC",
                    "FK",
                    "GF",
                    "GY",
                    "PE",
                    "PY",
                    "SR",
                    "UY",
                    "VE",
                    // Bouvet Island, South Georgia: UN South America, not Antarctica.
                    "BV",
                    "GS"
                )
        )

    /** Each continent's key markets, most important first. */
    private val ranked: Map<String, List<String>> =
        mapOf(
            AFRICA to listOf("ZA", "EG", "NG", "MA", "KE"),
            ASIA to
                listOf("JP", "CN", "HK", "SG", "IN", "KR", "TW", "AE", "SA", "IL", "MY", "TH", "ID", "PH", "VN"),
            EUROPE to
                listOf("GB", "DE", "FR", "CH", "NL", "IE", "LU", "SE", "IT", "ES", "DK", "NO", "BE", "FI", "AT", "PL"),
            // Bermuda and Cayman: reinsurance and fund domiciles.
            NORTH_AMERICA to listOf("US", "CA", "MX", "BM", "KY", "PA"),
            OCEANIA to listOf("AU", "NZ"),
            SOUTH_AMERICA to listOf("BR", "CL", "CO", "AR", "PE")
        )

    private val byCountry: Map<String, String> =
        countries.flatMap { (continent, codes) -> codes.map { it to continent } }.toMap()

    private val ranks: Map<String, Int> =
        ranked.values.flatMap { codes -> codes.mapIndexed { index, code -> code to index + 1 } }.toMap()

    init {
        check(countries.values.sumOf { it.size } == byCountry.size) { "A country is listed on two continents" }
        ranked.forEach { (continent, codes) ->
            check(codes.all { byCountry[it] == continent }) { "A ranked country is not on $continent" }
        }
        check(ranked.values.sumOf { it.size } == ranks.size) { "A country is ranked twice" }
    }

    /** The rank of [countryCode] among its continent's key markets, from 1, or null when unranked. */
    fun sortOrder(countryCode: String): Int? = ranks[countryCode.uppercase()]

    /** The continent of [countryCode] in any case, or null for Antarctica or a code that is not a country. */
    fun of(countryCode: String): String? = byCountry[countryCode.uppercase()]
}