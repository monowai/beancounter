package com.beancounter.marketdata.currency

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
    fun `should rank only countries on their own continent, each once`() {
        Continents.RANKED.forEach { (continent, codes) ->
            assertThat(codes).doesNotHaveDuplicates()
            assertThat(codes).allMatch { Continents.of(it) == continent }
        }
        assertThat(Continents.sortOrder("US")).isEqualTo(1)
        assertThat(Continents.sortOrder("SG")).isEqualTo(4)
        assertThat(Continents.sortOrder("FJ")).isNull()
    }

    @Test
    fun `should name only the six continents in A-Z order`() {
        assertThat(Continents.ORDER).containsExactly(
            "Africa",
            "Asia",
            "Europe",
            "North America",
            "Oceania",
            "South America"
        )
        assertThat(Continents.byCountry.values.toSet()).containsExactlyInAnyOrderElementsOf(Continents.ORDER)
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