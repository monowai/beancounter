package com.beancounter.common.contracts

/**
 * Request for prices across multiple dates and assets in a single call.
 * Used by performance calculations to avoid per-date HTTP round-trips.
 *
 * [splits], by asset id, are those the caller knows of from its own trns. They fill in for
 * stored price rows that never recorded one.
 *
 * [closesOnly] asks for [BulkPriceResponse.closes] in place of the price rows. A chart asks for a price
 * per asset per day, and each row repeats its whole asset.
 */
data class BulkPriceRequest(
    val dates: List<String> = listOf(),
    val assets: List<PriceAsset> = listOf(),
    val splits: Map<String, List<SplitEvent>> = emptyMap(),
    val closesOnly: Boolean = false
)