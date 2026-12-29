package com.beancounter.common.contracts

import com.beancounter.common.utils.BcJson
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** What a client sees of a performance point. */
class PerformanceDataPointJsonTest {
    @Test
    fun `should keep the working figures of a point from clients`() {
        val point =
            PerformanceDataPoint(
                date = LocalDate.of(2024, 6, 3),
                valueBeforeFlow = BigDecimal("100"),
                holdsUnits = true
            )

        val json = BcJson.objectMapper.readTree(BcJson.objectMapper.writeValueAsString(point))

        assertThat(json.has("marketValue")).isTrue()
        assertThat(json.has("valueBeforeFlow")).isFalse()
        assertThat(json.has("holdsUnits")).isFalse()
    }
}