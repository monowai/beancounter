package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.model.Currency
import com.beancounter.position.irr.GROWTH_BASE
import com.beancounter.position.performance.cache.CachedSnapshot
import java.math.BigDecimal
import java.time.LocalDate

/** Portfolios that count the same holdings on every day, each of which is shown. */
internal fun AggregatePerformanceComposer.compose(
    perPortfolio: List<List<CachedSnapshot>>,
    displayCurrency: Currency
): AggregatedPerformanceResponse = compose(allCounted(perPortfolio), displayCurrency) { true }

/** The growth of 1000 of one portfolio, by day. */
internal fun growthOf1000(snapshots: List<CachedSnapshot>): List<BigDecimal?> =
    ComposedChart(allCounted(listOf(snapshots)), isSinceStart = false) { true }
        .days
        .map { it.growth?.multiply(GROWTH_BASE) }

private fun allCounted(perPortfolio: List<List<CachedSnapshot>>) =
    listOf(ChartRun(LocalDate.MIN, perPortfolio.map { ChartPart(it) }))