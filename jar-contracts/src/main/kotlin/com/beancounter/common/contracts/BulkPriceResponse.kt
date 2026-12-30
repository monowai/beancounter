package com.beancounter.common.contracts

import com.beancounter.common.model.MarketData
import java.math.BigDecimal

/**
 * Response containing prices keyed by date string for O(1) per-date lookup.
 *
 * Every close is on the latest share basis, so a series reads across a split. A quantity held
 * before the split is not. [splitFactors] bridges them: by date, then asset id, how many of the
 * latest shares one share held on that date has become. Absent when it is one. Close times
 * factor is the price as traded that day.
 *
 * [closes], by date, then asset id, stand in for [data] when the request asks for closes only.
 */
data class BulkPriceResponse(
    override val data: Map<String, Collection<MarketData>> = emptyMap(),
    val splitFactors: Map<String, Map<String, BigDecimal>> = emptyMap(),
    val closes: Map<String, Map<String, BigDecimal>> = emptyMap()
) : Payload<Map<String, Collection<MarketData>>> {
    /** The close of every row in [data], in place of the rows. */
    fun toClosesOnly(): BulkPriceResponse =
        copy(
            data = emptyMap(),
            closes = data.mapValues { (_, rows) -> rows.associate { it.asset.id to it.close } }
        )
}