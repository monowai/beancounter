package com.beancounter.marketdata.currency

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import java.nio.charset.StandardCharsets

/**
 * The migration that backfilled institutions carries the currency to country table as it
 * stood then. The live table may grow, but must still name the same country for every pair
 * the migration used: the migration is history and is never edited.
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
    fun `should name the same country for every currency the backfill migration used`() {
        val migration = migrationTable()
        assertThat(migration).isNotEmpty
        assertThat(CountryOfCurrency.byCurrency).containsAllEntriesOf(migration)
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