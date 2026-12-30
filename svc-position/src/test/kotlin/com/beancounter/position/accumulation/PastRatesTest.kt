package com.beancounter.position.accumulation

import com.beancounter.common.contracts.CacheChangeType
import com.beancounter.common.contracts.CacheInvalidationEvent
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.performance.cache.CacheInvalidationConsumer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

class PastRatesTest {
    private val today = DateUtils().date
    private val traded = today.minusDays(40)
    private val pair = IsoCurrencyPair("USD", "NZD")
    private val rates = PastRates()
    private val asked = mutableListOf<LocalDate>()

    private fun rateOn(
        day: LocalDate,
        market: String?
    ): BigDecimal? =
        rates.of(setOf(day to pair)) { missing ->
            asked += missing.map { it.first }
            market?.let { rate -> missing.associateWith { BigDecimal(rate) } }.orEmpty()
        }[day to pair]

    @Test
    fun `should ask once for the rate of a day gone by, and again when that day changed`() {
        val consumer = CacheInvalidationConsumer(mock(), rates).performanceCacheInvalidation()

        assertThat(listOf(rateOn(traded, "1.50"), rateOn(traded, "1.60"))).containsOnly(BigDecimal("1.50"))
        // Another day's rates do not touch it, but those of a day whose rate it can still have do.
        consumer.accept(CacheInvalidationEvent(changeType = CacheChangeType.FX, fromDate = traded.plusDays(1)))
        assertThat(rateOn(traded, "1.60")).isEqualByComparingTo("1.50")
        consumer.accept(CacheInvalidationEvent(changeType = CacheChangeType.FX, fromDate = traded.minusDays(10)))
        assertThat(rateOn(traded, "1.60")).isEqualByComparingTo("1.60")
        assertThat(asked).hasSize(2)
    }

    @Test
    fun `should not keep the rate of today, nor that a day has none`() {
        assertThat(listOf(rateOn(today, "1.50"), rateOn(today, "1.60")))
            .containsExactly(BigDecimal("1.50"), BigDecimal("1.60"))
        assertThat(listOf(rateOn(traded, null), rateOn(traded, "1.60"))).containsExactly(null, BigDecimal("1.60"))
    }

    @Test
    fun `should not keep what was read while its day changed`() {
        rates.of(setOf(traded to pair)) { missing ->
            rates.forget(traded)
            missing.associateWith { BigDecimal("1.50") }
        }

        assertThat(rateOn(traded, "1.60")).isEqualByComparingTo("1.60")
    }
}