package com.beancounter.position.performance

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.sumKnown
import java.math.BigDecimal
import java.time.LocalDate
import java.util.NavigableMap
import java.util.TreeMap

private fun MarketData.key(): String = "${asset.market.code}:${asset.code}"

private fun Position.key(): String = "${asset.market.code}:${asset.code}"

/**
 * One performance pass's prices and FX rates, pre-fetched for every valuation date
 * and keyed by ISO date.
 *
 * A replay holds the quantities of each day, so it needs each day's price as traded. svc-data's
 * closes are on the latest share basis instead, whatever basis their provider stored them on;
 * [asTraded] converts them, and nothing else does.
 */
class HistoricalPrices(
    private val prices: BulkPriceResponse,
    private val fxCache: Map<String, FxPairResults>,
    private val boundary: TwrBoundary
) {
    /**
     * The most recent [MarketData] per asset across every date in the pass.
     * PRIVATE-market assets (off-market property, etc.) are stamped by
     * PrivateMarketDataProvider with a single latest-price row and no daily
     * history, so the per-date lookup only ever finds a row on that one date;
     * every other valuation date needs this one.
     * Zero is what that provider gives when it has no price, so it never hides an earlier one.
     * Computed once per pass, not per date.
     */
    private val latestPriceIndex: Map<String, MarketData> =
        buildMap {
            for (marketData in prices.data.values
                .flatten()
                .filter { it.close.signum() > 0 }) {
                val existing = get(marketData.key())
                if (existing == null || marketData.priceDate.isAfter(existing.priceDate)) {
                    put(marketData.key(), marketData)
                }
            }
        }

    /**
     * Each asset's price rows by the date they were asked for, so that a date without one can be given
     * the last there was. Listed assets only: a PRIVATE one has [latestPriceIndex].
     */
    private val history: Map<String, NavigableMap<LocalDate, MarketData>> by lazy {
        val byAsset = mutableMapOf<String, NavigableMap<LocalDate, MarketData>>()
        prices.data.forEach { (date, rows) ->
            rows.forEach { byAsset.getOrPut(it.key()) { TreeMap() }[LocalDate.parse(date)] = it }
        }
        byAsset
    }

    /** Prices as they stood on [date]. */
    fun on(date: LocalDate): PricesOnDate {
        val dateStr = date.toString()
        return PricesOnDate(
            prices.data[dateStr].orEmpty().associate { it.key() to it.asTradedOn(dateStr) },
            fxCache[dateStr]?.rates.orEmpty(),
            latestPriceIndex,
            { key -> history[key]?.lowerEntry(date)?.value?.asTradedOn(dateStr) },
            boundary
        )
    }

    /** The close per share as held on [dateStr], before any later split. */
    private fun MarketData.asTradedOn(dateStr: String): BigDecimal =
        prices.splitFactors[dateStr]?.get(asset.id)?.let(close::multiply) ?: close
}

/** One valuation date's prices and FX rates within a [HistoricalPrices] pass. */
class PricesOnDate internal constructor(
    private val closes: Map<String, BigDecimal>,
    private val rates: Map<IsoCurrencyPair, FxRate>,
    private val latestPriceIndex: Map<String, MarketData>,
    private val lastKnownClose: (String) -> BigDecimal?,
    private val boundary: TwrBoundary
) {
    private val cashUtils = CashUtils()

    /**
     * Total market value of [positions] in [currency]. For each position with
     * non-zero quantity: quantity * [unitValue]. Null when one of them has no price or rate: what the rest
     * come to is not the portfolio's value. Assets outside the TWR boundary are left out; see
     * [TwrBoundary.isExcluded].
     */
    fun marketValue(
        positions: Positions,
        currency: Currency
    ): BigDecimal? =
        boundary
            .held(positions)
            .map { unitValue(it, currency)?.multiply(it.quantityValues.getTotal()) }
            .sumKnown()

    /**
     * [marketValue] with a holding that has no price that day at its own last known one. Null when one
     * never had a price, or has no rate.
     */
    fun growthValue(
        positions: Positions,
        currency: Currency
    ): BigDecimal? =
        boundary
            .held(positions)
            .map { lastKnownValue(it, currency)?.multiply(it.quantityValues.getTotal()) }
            .sumKnown()

    private fun lastKnownValue(
        pos: Position,
        currency: Currency
    ): BigDecimal? = (unitPriceOf(pos) ?: lastKnownClose(pos.key())) convertedAt rate(pos, currency)

    /**
     * Value of one unit of [pos] in [currency]: price * fx(trade -> currency).
     * A cash unit is worth one of its currency, so needs no price. Null when a non-cash asset
     * has no price, or there is no rate that day.
     */
    fun unitValue(
        pos: Position,
        currency: Currency
    ): BigDecimal? = unitPriceOf(pos) convertedAt rate(pos, currency)

    /**
     * What one unit of [pos] moved in or out at: its value at its last known price, or, when it never had
     * one, the average cost it is carried at in [currency]. Null when it has neither.
     */
    fun transferValue(
        pos: Position,
        currency: Currency
    ): BigDecimal? = lastKnownValue(pos, currency) ?: averageCost(pos, currency)

    private fun unitPriceOf(pos: Position): BigDecimal? =
        if (cashUtils.isCash(pos.asset)) BigDecimal.ONE else unitPrice(pos)

    private fun averageCost(
        pos: Position,
        currency: Currency
    ): BigDecimal? =
        pos.moneyValues.values
            .firstOrNull { it.currency.code == currency.code }
            ?.averageCost
            ?.takeIf { it.signum() != 0 }

    private fun rate(
        pos: Position,
        currency: Currency
    ): BigDecimal? {
        val tradeCcy = pos.moneyValues[Position.In.TRADE]?.currency ?: pos.asset.market.currency
        return if (tradeCcy.code == currency.code) {
            BigDecimal.ONE
        } else {
            rates[IsoCurrencyPair(tradeCcy.code, currency.code)]?.rate
        }
    }

    /**
     * Close on the date, else a PRIVATE asset's latest known price: it only ever gets one row, stamped
     * today by PrivateMarketDataProvider, and is worth what it was last stated to be. Null when
     * neither is known. A listed asset that closed at zero is worth nothing; see [latestPriceIndex] for
     * a PRIVATE one.
     */
    private fun unitPrice(pos: Position): BigDecimal? {
        val key = pos.key()
        val onDate = closes[key]
        return if (pos.asset.market.code == TwrBoundary.PRIVATE_MARKET) {
            onDate?.takeIf { it.signum() > 0 } ?: latestPriceIndex[key]?.close
        } else {
            onDate
        }
    }
}