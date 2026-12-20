package com.beancounter.marketdata.country

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * The order a country picker shows: the caller's own country, then the rest by continent.
 */
class CountriesTest {
    @Test
    fun `should put the own country first and never repeat it`() {
        val countries = Countries.ordered("SG")

        assertThat(countries.first()).isEqualTo(Country("SG", "Singapore", "Asia", own = true))
        assertThat(countries.filter { it.code == "SG" }).hasSize(1)
        assertThat(countries.drop(1).none { it.own }).isTrue()
        assertThat(countries).hasSize(Locale.getISOCountries().size)
    }

    @Test
    fun `should give no own entry when there is no own country`() {
        val countries = Countries.ordered(null)

        assertThat(countries.none { it.own }).isTrue()
        assertThat(countries).hasSize(Locale.getISOCountries().size)
        assertThat(countries.first().continent).isEqualTo("Africa")
    }

    @Test
    fun `should group the rest by continent A-Z`() {
        val continents = Countries.ordered("NZ").drop(1).map { it.continent }

        assertThat(continents.distinct()).containsExactly(
            "Africa",
            "Antarctica",
            "Asia",
            "Europe",
            "North America",
            "Oceania",
            "South America"
        )
        // Adjacent runs: each continent appears as one block.
        assertThat(continents.zipWithNext().count { (a, b) -> a != b }).isEqualTo(6)
    }

    @Test
    fun `should sort countries A-Z by English name within a continent`() {
        val oceania = Countries.ordered(null).filter { it.continent == "Oceania" }.map { it.name }

        assertThat(oceania).isSortedAccordingTo(String.CASE_INSENSITIVE_ORDER)
        assertThat(oceania).contains("Australia", "New Zealand")
    }

    @Test
    fun `should sort an accented name by its letters, not after Z`() {
        val europe = Countries.ordered(null).filter { it.continent == "Europe" }.map { it.name }

        assertThat(europe.take(2)).containsExactly("Åland Islands", "Albania")
    }

    @Test
    fun `should take the stored country before the base currency's`() {
        assertThat(Countries.ownOf("nz", "SGD")).isEqualTo("NZ")
        assertThat(Countries.ownOf(null, "SGD")).isEqualTo("SG")
        assertThat(Countries.ownOf(null, "EUR")).isNull()
    }
}