package com.beancounter.marketdata.providers.eodhd

import com.beancounter.marketdata.providers.eodhd.model.EodhdSplit
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Component

/** The splits EODHD knows of for a symbol. */
@Component
class EodhdSplits(
    private val eodhdConfig: EodhdConfig,
    private val eodhdProxy: EodhdProxy
) {
    /** Cached, a provider error is not: without the splits a price from before one cannot be told. */
    @Cacheable("eodhd.asset.split")
    fun of(symbol: String): List<EodhdSplit> = eodhdProxy.getSplits(symbol, eodhdConfig.apiKey)
}