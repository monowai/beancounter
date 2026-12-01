package com.beancounter.marketdata.markets

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class UsMarketsTest {
    @Test
    fun `should recognise each US market code in any case`() {
        assertThat(listOf("US", "nasdaq", "NYSE", "Amex").all { UsMarkets.contains(it) }).isTrue()
    }

    @Test
    fun `should reject other markets and fragments of US codes`() {
        assertThat(listOf("LSE", "ASX", "SE", "AS", "").none { UsMarkets.contains(it) }).isTrue()
    }
}