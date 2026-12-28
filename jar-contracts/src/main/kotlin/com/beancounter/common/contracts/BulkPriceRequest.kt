package com.beancounter.common.contracts

/**
 * Request for prices across multiple dates and assets in a single call.
 * Used by performance calculations to avoid per-date HTTP round-trips.
 *
 * [splits], by asset id, are those the caller knows of from its own trns. They fill in for
 * stored price rows that never recorded one.
 */
data class BulkPriceRequest(
    val dates: List<String> = listOf(),
    val assets: List<PriceAsset> = listOf(),
    val splits: Map<String, List<SplitEvent>> = emptyMap()
)