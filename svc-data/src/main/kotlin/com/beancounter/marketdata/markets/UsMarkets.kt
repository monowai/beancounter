package com.beancounter.marketdata.markets

/** BC market codes for US listings: the US market and the US exchanges. */
object UsMarkets {
    private val codes = setOf("US", "NASDAQ", "NYSE", "AMEX")

    fun contains(marketCode: String) = marketCode.uppercase() in codes
}