package com.beancounter.position.performance

import com.beancounter.common.contracts.AggregatedPerformanceResponse
import com.beancounter.common.model.Currency
import com.beancounter.position.performance.cache.CachedSnapshot
import java.time.LocalDate

/** Portfolios that count the same holdings on every day, each of which is shown. */
internal fun AggregatePerformanceComposer.compose(
    perPortfolio: List<List<CachedSnapshot>>,
    displayCurrency: Currency
): AggregatedPerformanceResponse =
    compose(listOf(ChartRun(LocalDate.MIN, perPortfolio.map { ChartPart(it) })), displayCurrency) { true }