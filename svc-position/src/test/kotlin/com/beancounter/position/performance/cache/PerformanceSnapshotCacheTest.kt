package com.beancounter.position.performance.cache

import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.performance.LeftOutTime
import com.beancounter.position.performance.MemoryCache
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class PerformanceSnapshotCacheTest {
    private val today = LocalDate.of(2026, 6, 30)
    private val bought = LocalDate.of(2026, 1, 5)
    private val sold = LocalDate.of(2026, 3, 2)
    private val again = LocalDate.of(2026, 5, 4)
    private val shares = LeftOut("asset", "AAA", "Shares", LeftOut.Reason.NO_COST)
    private val portfolio = Portfolio("own", currency = USD, base = USD)
    private val cache = PerformanceSnapshotCache(MemoryCache())

    @Test
    fun `should keep a series without one time of a holding apart from one without all of them`() {
        // Another portfolio held it all the while in the one chart, and in the other none did when this one had sold it.
        val untilSold = Omitted(listOf(LeftOutTime(shares, bought, to = sold, next = again)))
        val throughout = Omitted(listOf(LeftOutTime(shares, bought)))
        val worth = { value: String -> listOf(snapshot(value)) }

        cache.store(portfolio, worth("100"), throughout)
        cache.store(portfolio, worth("250"), untilSold)

        assertThat(cache.fresh(portfolio, today, throughout)).isEqualTo(worth("100"))
        assertThat(cache.fresh(portfolio, today, untilSold)).isEqualTo(worth("250"))
    }

    private fun snapshot(value: String) =
        CachedSnapshot(
            valuationDate = today,
            marketValue = BigDecimal(value),
            externalCashFlow = BigDecimal.ZERO,
            netContributions = BigDecimal.ZERO,
            cumulativeDividends = BigDecimal.ZERO
        )
}