package com.beancounter.common.model

import com.beancounter.common.utils.BcJson.Companion.objectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** A valuation's group returns are worked out when they are read, and JSON carries them as any other value. */
class GroupReturnsTest {
    private val returns =
        mapOf(GroupByPreference.SECTOR to mapOf("Energy" to mapOf(Position.In.BASE to BigDecimal("0.12"))))

    @Test
    fun `should work out group returns once, when first read`() {
        var worked = 0
        val positions = Positions()
        positions.groupReturnsFrom {
            worked++
            returns
        }

        assertThat(worked).isZero()
        repeat(2) { assertThat(positions.groupReturns).isEqualTo(returns) }
        assertThat(worked).isEqualTo(1)
    }

    @Test
    fun `should write and read group returns under one name`() {
        val positions = Positions().apply { groupReturnsFrom { returns } }
        val json = objectMapper.writeValueAsString(positions)

        assertThat(
            objectMapper
                .readTree(json)
                .propertyNames()
                .filter { it.startsWith("group") }
        ).containsExactly("groupReturns")
        assertThat(objectMapper.readValue(json, Positions::class.java).groupReturns).isEqualTo(returns)
    }

    @Test
    fun `should write no group returns for positions that were not valued`() {
        assertThat(objectMapper.readTree(objectMapper.writeValueAsString(Positions())).get("groupReturns")).isEmpty()
    }
}