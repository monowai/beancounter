package com.beancounter.position.performance

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.model.Currency
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.sumKnown
import java.math.BigDecimal
import java.time.LocalDate
import java.util.NavigableMap
import java.util.TreeMap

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
    /** By ISO date, then asset id. bc-data answers with whole rows until it knows to send closes alone. */
    private val closes: Map<String, Map<String, BigDecimal>> =
        prices.closes.ifEmpty { prices.toClosesOnly().closes }

    /**
     * Each asset's closes by the date they were asked for, so that a date without one can be given
     * the last there was.
     */
    private val history: Map<String, NavigableMap<LocalDate, BigDecimal>> by lazy {
        val byAsset = mutableMapOf<String, NavigableMap<LocalDate, BigDecimal>>()
        closes.forEach { (date, onDate) ->
            onDate.forEach { (assetId, close) ->
                byAsset.getOrPut(assetId) { TreeMap() }[LocalDate.parse(date)] = close
            }
        }
        byAsset
    }

    /** Each pair's rates by date, for a date without one. */
    private val rateHistory: Map<IsoCurrencyPair, NavigableMap<LocalDate, BigDecimal>> by lazy {
        val byPair = mutableMapOf<IsoCurrencyPair, NavigableMap<LocalDate, BigDecimal>>()
        fxCache.forEach { (date, onDate) ->
            onDate.rates.forEach { (pair, fx) -> byPair.getOrPut(pair) { TreeMap() }[LocalDate.parse(date)] = fx.rate }
        }
        byPair
    }

    /** Prices as they stood on [date]. */
    fun on(date: LocalDate): PricesOnDate {
        val dateStr = date.toString()
        val onDate = closes[dateStr].orEmpty()
        val factors = prices.splitFactors[dateStr].orEmpty()
        // The close per share as held on the date, before any later split.
        val asTraded = { assetId: String, close: BigDecimal? ->
            factors[assetId]?.let { close?.multiply(it) } ?: close
        }
        return PricesOnDate(
            { id -> asTraded(id, onDate[id]) },
            { pair -> fxCache[dateStr]?.rates?.get(pair)?.rate },
            ::latestPrice,
            LastKnown(
                { id -> asTraded(id, history[id]?.lowerEntry(date)?.value) },
                { pair -> rateHistory[pair]?.lowerEntry(date)?.value }
            ),
            boundary
        )
    }

    /**
     * An asset's most recent close across every date in the pass. A PRIVATE asset (off-market property,
     * etc.) gets a single latest-price row and no daily history, so every other valuation date needs
     * this one. Zero is what its provider gives when it has no price, so it never hides an earlier one.
     */
    private fun latestPrice(assetId: String): BigDecimal? =
        history[assetId]?.descendingMap()?.values?.firstOrNull { it.signum() > 0 }
}

/** The last close and rate before a date, for growth over a day that has none. */
internal class LastKnown(
    val close: (String) -> BigDecimal?,
    val rate: (IsoCurrencyPair) -> BigDecimal?
)

/** One valuation date's prices and FX rates within a [HistoricalPrices] pass. */
class PricesOnDate internal constructor(
    private val close: (String) -> BigDecimal?,
    private val rateOf: (IsoCurrencyPair) -> BigDecimal?,
    private val latestPrice: (String) -> BigDecimal?,
    private val lastKnown: LastKnown,
    private val boundary: TwrBoundary
) {
    private val cashUtils = CashUtils()

    /**
     * Total market value of [positions] in [currency]. For each position with
     * non-zero quantity: quantity * [unitValue]. Null when one of them has no price or rate: what the rest
     * come to is not the portfolio's value. Assets outside the TWR [boundary] are left out; see
     * [TwrBoundary.isExcluded].
     */
    fun marketValue(
        positions: Positions,
        currency: Currency,
        boundary: TwrBoundary = this.boundary
    ): BigDecimal? =
        boundary
            .held(positions)
            .map { unitValue(it, currency)?.multiply(it.quantityValues.getTotal()) }
            .sumKnown()

    /**
     * [marketValue] with a holding that has no price or rate that day at its own last known one. Null when
     * one never had either.
     */
    fun growthValue(
        positions: Positions,
        currency: Currency,
        boundary: TwrBoundary = this.boundary
    ): BigDecimal? =
        boundary
            .held(positions)
            .map { lastKnownValue(it, currency)?.multiply(it.quantityValues.getTotal()) }
            .sumKnown()

    private fun lastKnownValue(
        pos: Position,
        currency: Currency
    ): BigDecimal? =
        (unitPriceOf(pos) ?: lastKnown.close(pos.asset.id)) convertedAt
            rate(pos, currency) { rateOf(it) ?: lastKnown.rate(it) }

    /**
     * Value of one unit of [pos] in [currency]: price * fx(trade -> currency).
     * A cash unit is worth one of its currency, so needs no price. Null when a non-cash asset
     * has no price, or there is no rate that day.
     */
    fun unitValue(
        pos: Position,
        currency: Currency
    ): BigDecimal? = unitPriceOf(pos) convertedAt rate(pos, currency, rateOf)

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
        currency: Currency,
        from: (IsoCurrencyPair) -> BigDecimal?
    ): BigDecimal? {
        val tradeCcy = pos.moneyValues[Position.In.TRADE]?.currency ?: pos.asset.market.currency
        return if (tradeCcy.code == currency.code) {
            BigDecimal.ONE
        } else {
            from(IsoCurrencyPair(tradeCcy.code, currency.code))
        }
    }

    /**
     * Close on the date, else a PRIVATE asset's latest known price: it only ever gets one row, stamped
     * today by PrivateMarketDataProvider, and is worth what it was last stated to be. Null when
     * neither is known. A listed asset that closed at zero is worth nothing; see [latestPrice] for a
     * PRIVATE one.
     */
    private fun unitPrice(pos: Position): BigDecimal? {
        val onDate = close(pos.asset.id)
        return if (pos.asset.market.code == TwrBoundary.PRIVATE_MARKET) {
            onDate?.takeIf { it.signum() > 0 } ?: latestPrice(pos.asset.id)
        } else {
            onDate
        }
    }
}