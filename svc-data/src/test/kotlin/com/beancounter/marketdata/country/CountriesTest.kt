package com.beancounter.marketdata.country

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.text.Collator
import java.util.Locale

/**
 * The order a country picker shows: the caller's own country, then the rest by continent,
 * the key markets of each continent first.
 */
class CountriesTest {
    private val pickable = Locale.getISOCountries().size - 1 // Antarctica is never listed

    private fun continent(
        name: String,
        own: String? = null
    ): List<String> = Countries.ordered(own).filter { it.continent == name && !it.own }.map { it.code }

    @Test
    fun `should put the own country first and never repeat it`() {
        val countries = Countries.ordered("SG")

        assertThat(countries.first()).isEqualTo(Country("SG", "Singapore", "Asia", own = true, sortOrder = 4))
        assertThat(countries.filter { it.code == "SG" }).hasSize(1)
        assertThat(countries.drop(1).none { it.own }).isTrue()
        assertThat(countries).hasSize(pickable)
    }

    @Test
    fun `should take the own country out of its ranked place`() {
        val asia = continent("Asia", own = "HK")

        assertThat(asia).doesNotContain("HK")
        assertThat(asia.take(3)).containsExactly("JP", "CN", "SG")
    }

    @Test
    fun `should give no own entry when there is no own country`() {
        val countries = Countries.ordered(null)

        assertThat(countries.none { it.own }).isTrue()
        assertThat(countries).hasSize(pickable)
        assertThat(countries.first().code).isEqualTo("ZA")
    }

    @Test
    fun `should group the rest by continent A-Z with no Antarctica`() {
        val countries = Countries.ordered("NZ").drop(1)
        val continents = countries.map { it.continent }

        assertThat(continents.distinct()).containsExactly(
            "Africa",
            "Asia",
            "Europe",
            "North America",
            "Oceania",
            "South America"
        )
        // Adjacent runs: each continent appears as one block.
        assertThat(continents.zipWithNext().count { (a, b) -> a != b }).isEqualTo(5)
        assertThat(countries.map { it.code }).doesNotContain("AQ")
    }

    @Test
    fun `should list the key markets of a continent first in rank order`() {
        val asia = continent("Asia")
        assertThat(asia.indexOf("HK")).isLessThan(asia.indexOf("ID"))
        assertThat(asia.indexOf("SG")).isLessThan(asia.indexOf("ID"))
        val ranked = asia.takeWhile { Continents.sortOrder(it) != null }
        assertThat(ranked.map { Continents.sortOrder(it) }).isEqualTo((1..ranked.size).toList())
        assertThat(ranked).hasSize(15)

        assertThat(continent("North America").take(2)).containsExactly("US", "CA")
    }

    @Test
    fun `should follow the ranked countries with the rest A-Z by English name`() {
        val europe = Countries.ordered(null).filter { it.continent == "Europe" }
        val rest = europe.dropWhile { it.sortOrder != null }

        assertThat(europe.size - rest.size).isEqualTo(16)

        assertThat(rest.none { it.sortOrder != null }).isTrue()
        assertThat(rest.map { it.name }).isSortedAccordingTo(Collator.getInstance(Locale.ENGLISH))
        // An accented name sorts by its letters, not after Z.
        assertThat(rest.take(2).map { it.name }).containsExactly("Åland Islands", "Albania")
    }

    @Test
    fun `should carry each ranked country's sort order`() {
        val byCode = Countries.ordered(null).associateBy { it.code }

        assertThat(byCode.getValue("US").sortOrder).isEqualTo(1)
        assertThat(byCode.getValue("CA").sortOrder).isEqualTo(2)
        assertThat(byCode.getValue("FJ").sortOrder).isNull()
    }

    @Test
    fun `should upper-case and trim an ISO country and refuse anything else`() {
        assertThat(Countries.isoCountry(" sg ")).isEqualTo("SG")
        assertThat(Countries.isoCountry("GB")).isEqualTo("GB")
        assertThat(Countries.isoCountry("ZZ")).isNull()
        assertThat(Countries.isoCountry("SGP")).isNull()
        assertThat(Countries.isoCountry("S")).isNull()
        assertThat(Countries.isoCountry("")).isNull()
        assertThat(Countries.isoCountry(null)).isNull()
    }
}