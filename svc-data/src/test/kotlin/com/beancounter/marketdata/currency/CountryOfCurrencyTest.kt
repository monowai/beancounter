package com.beancounter.marketdata.currency

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import java.nio.charset.StandardCharsets

/**
 * The currency to country table is kept twice: in Kotlin for the service and in the
 * migration that backfilled institutions. They must say the same thing.
 */
class CountryOfCurrencyTest {
    private val pair = Regex("""\('([A-Z]{3})',\s*'([A-Z]{2})'\)""")

    private fun migrationTable(): Map<String, String> {
        val sql =
            ClassPathResource("db/migration/V66__institution_country.sql")
                .inputStream
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
        return pair.findAll(sql).associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun `should hold the same currency to country table as the backfill migration`() {
        assertThat(migrationTable()).isNotEmpty.isEqualTo(CountryOfCurrency.byCurrency)
    }

    @Test
    fun `should name one country for a single-country currency whatever its case`() {
        assertThat(CountryOfCurrency.of("SGD")).isEqualTo("SG")
        assertThat(CountryOfCurrency.of("nzd")).isEqualTo("NZ")
        assertThat(CountryOfCurrency.of("GBP")).isEqualTo("GB")
    }

    @Test
    fun `should name no country for EUR or an unlisted currency`() {
        assertThat(CountryOfCurrency.of("EUR")).isNull()
        assertThat(CountryOfCurrency.of("XAU")).isNull()
    }

    @Test
    fun `should map every currency to a valid ISO country`() {
        assertThat(CountryOfCurrency.byCurrency.values.map { CountryOfCurrency.isoCountry(it) })
            .containsExactlyElementsOf(CountryOfCurrency.byCurrency.values)
    }

    @Test
    fun `should upper-case and trim an ISO country and refuse anything else`() {
        assertThat(CountryOfCurrency.isoCountry(" sg ")).isEqualTo("SG")
        assertThat(CountryOfCurrency.isoCountry("GB")).isEqualTo("GB")
        assertThat(CountryOfCurrency.isoCountry("ZZ")).isNull()
        assertThat(CountryOfCurrency.isoCountry("SGP")).isNull()
        assertThat(CountryOfCurrency.isoCountry("S")).isNull()
        assertThat(CountryOfCurrency.isoCountry("")).isNull()
        assertThat(CountryOfCurrency.isoCountry(null)).isNull()
    }
}