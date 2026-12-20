package com.beancounter.marketdata.country

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * Every country the JDK knows but Antarctica sits on one of six continents, by the UN geoscheme.
 */
class ContinentsTest {
    @Test
    fun `should map every ISO country except Antarctica to a continent`() {
        val unmapped = Locale.getISOCountries().filter { Continents.of(it) == null }

        assertThat(unmapped).containsExactly("AQ")
    }

    @Test
    fun `should rank each continent's key markets 1 to n, each once`() {
        val ranksByContinent =
            Locale
                .getISOCountries()
                .mapNotNull { code -> Continents.sortOrder(code)?.let { Continents.of(code) to it } }
                .groupBy({ it.first }, { it.second })

        assertThat(ranksByContinent.keys).doesNotContainNull()
        ranksByContinent.values.forEach { ranks ->
            assertThat(ranks.sorted()).isEqualTo((1..ranks.size).toList())
        }
        assertThat(Continents.sortOrder("US")).isEqualTo(1)
        assertThat(Continents.sortOrder("SG")).isEqualTo(4)
        assertThat(Continents.sortOrder("FJ")).isNull()
    }

    @Test
    fun `should name only the six continents in A-Z order`() {
        val continents =
            Locale
                .getISOCountries()
                .mapNotNull { Continents.of(it) }
                .distinct()
                .sorted()

        assertThat(continents).containsExactly(
            "Africa",
            "Asia",
            "Europe",
            "North America",
            "Oceania",
            "South America"
        )
    }

    @Test
    fun `should place countries by the UN geoscheme`() {
        assertThat(Continents.of("SG")).isEqualTo("Asia")
        assertThat(Continents.of("NZ")).isEqualTo("Oceania")
        assertThat(Continents.of("GB")).isEqualTo("Europe")
        assertThat(Continents.of("US")).isEqualTo("North America")
        assertThat(Continents.of("BR")).isEqualTo("South America")
        assertThat(Continents.of("ZA")).isEqualTo("Africa")
        assertThat(Continents.of("AQ")).isNull()
        assertThat(Continents.of("MX")).isEqualTo("North America")
        assertThat(Continents.of("TR")).isEqualTo("Asia")
        assertThat(Continents.of("RU")).isEqualTo("Europe")
    }

    @Test
    fun `should place a code in any case and nothing for an unknown code`() {
        assertThat(Continents.of("au")).isEqualTo("Oceania")
        assertThat(Continents.of("XX")).isNull()
    }
}