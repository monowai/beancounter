package com.beancounter.agent.tools

import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.knownIn
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.sumKnown
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

// Privacy-preserving projections of portfolio/position data sent to the LLM.
// Absolute monetary amounts (market value, cost basis, unrealised/realised gain,
// dividends, averages) are intentionally excluded — the user's dollar balances
// never reach the LLM provider. Only ratios, weights, percentages, and public
// market prices are exposed.

/**
 * Portfolio metadata with no dollar balances. `irr` is a decimal ratio.
 */
data class ScrubbedPortfolio(
    val code: String,
    val name: String,
    val currency: String,
    val baseCurrency: String,
    val irr: Double?
)

/**
 * Compact, columnar projection of positions for an LLM tool result.
 *
 * Field names live in [COLS] once. Each entry of [rows] is a positional list
 * aligned to [COLS] — typically ~75% smaller than the equivalent array of
 * named-field objects, and tool results are never cached, so the saving
 * applies on every chat turn.
 *
 * Closed (zero-quantity) positions are filtered out before this DTO is
 * built unless the caller asks for them (`includeClosed`), in which case a
 * trailing `closed` boolean column is appended so the LLM can tell a sold
 * holding from an open one. The default payload never carries that column.
 *
 * Column meanings (decimals throughout for ratios):
 *   assetCode, assetName, market   — public identifiers
 *   priceClose                     — public market price
 *   changePercent                  — today's price move (0.012 = +1.2%)
 *   xirr                           — money-weighted return, yearly from a year held
 *   weight                         — portfolio weight (0.125 = 12.5%)
 *   category                       — asset class
 *   opened                         — ISO date this position opened (YYYY-MM-DD,
 *                                    cleared on close, reset on reopen)
 *   lastTrade                      — ISO date of most recent transaction
 *   lastDividend                   — ISO date of most recent dividend
 *
 * `dayChangePercent` is the whole book's move today (0.012 = +1.2%): a ratio,
 * so no balance reaches the LLM.
 *
 * `leftOut` names the assets whose value is not known: `overallIrr`, `dayChangePercent` and the weights
 * are of the others.
 */
data class ScrubbedPositionResponse(
    val portfolioCode: String,
    val portfolioName: String,
    val baseCurrency: String,
    val asAt: String,
    val mixedCurrencies: Boolean,
    val overallIrr: Double?,
    val dayChangePercent: Double?,
    val cols: List<String> = COLS,
    val rows: List<List<Any?>>,
    val leftOut: List<String> = emptyList()
) {
    companion object {
        val COLS: List<String> =
            listOf(
                "assetCode",
                "assetName",
                "market",
                "priceClose",
                "changePercent",
                "xirr",
                "weight",
                "category",
                "opened",
                "lastTrade",
                "lastDividend"
            )

        /** Appended to whichever column set is in use when closed rows are requested. */
        const val CLOSED_COL = "closed"
    }
}

/**
 * Maps full domain models to their scrubbed projections.
 */
@Service
class ResponseScrubber {
    fun scrub(portfolio: Portfolio): ScrubbedPortfolio =
        ScrubbedPortfolio(
            code = portfolio.code,
            name = portfolio.name,
            currency = portfolio.currency.code,
            baseCurrency = portfolio.base.code,
            irr = portfolio.irr.toNullableDouble()
        )

    fun scrub(response: PortfoliosResponse): List<ScrubbedPortfolio> = response.data.map(::scrub)

    /**
     * @param includeClosed keep zero-quantity rows and append a `closed` column.
     *   Off by default: closed holdings only belong in an answer when the user
     *   asked about them or named one.
     */
    fun scrub(
        response: PositionResponse,
        includeClosed: Boolean = false
    ): ScrubbedPositionResponse {
        val positions = response.data
        // Drop closed (zero-quantity) rows server-side so the LLM never sees
        // them by default. Earlier the system prompt asked the LLM to filter
        // silently; it kept surfacing them in commentary anyway. Excluding
        // here is both cheaper (smaller payload) and behaviourally reliable.
        // The LLM opts in per call when the user asks about a sold holding.
        val rows =
            positions.positions.values
                .filter { includeClosed || !it.isClosed() }
                .map { scrubPositionRow(it, includeClosed) }
        val baseCols = ScrubbedPositionResponse.COLS
        return ScrubbedPositionResponse(
            portfolioCode = positions.portfolio.code,
            portfolioName = positions.portfolio.name,
            baseCurrency = positions.portfolio.base.code,
            asAt = positions.asAt,
            mixedCurrencies = positions.isMixedCurrencies,
            overallIrr =
                positions.totals[Position.In.PORTFOLIO]
                    ?.irr
                    ?.toNullableDouble(),
            dayChangePercent = dayChangePercent(positions),
            cols = if (includeClosed) baseCols + ScrubbedPositionResponse.CLOSED_COL else baseCols,
            rows = rows,
            leftOut =
                positions.positions.values
                    .knownIn(Position.In.PORTFOLIO)
                    .leftOut
                    .map { it.code }
        )
    }

    /**
     * The whole book's move today as a decimal: the day's gain over yesterday's
     * value, in the PORTFOLIO bucket. A position only contributes a gain when
     * its price moved. A holding without a value is left out. Null when nothing moved,
     * or there is no value to measure.
     */
    private fun dayChangePercent(positions: Positions): Double? {
        val known = positions.positions.values.knownIn(Position.In.PORTFOLIO)
        val moved =
            known.counted
                .map { it.getMoneyValues(Position.In.PORTFOLIO) }
                .filter { it.priceData.changePercent?.signum() != 0 }
        val gain = moved.map { it.gainOnDay }.sumKnown()
        val yesterday = known.total minusKnown gain
        return bothKnown(gain, yesterday?.takeIf { moved.isNotEmpty() && it.signum() != 0 }) { change, from ->
            change.divide(from, DAY_CHANGE_SCALE, RoundingMode.HALF_UP).toDouble()
        }
    }

    private fun Position.isClosed(): Boolean = quantityValues.getTotal().signum() == 0

    private fun scrubPositionRow(
        position: Position,
        includeClosed: Boolean
    ): List<Any?> {
        val portfolioBucket = position.moneyValues[Position.In.PORTFOLIO]
        val price = portfolioBucket?.priceData
        val asset = position.asset
        val base =
            listOf(
                asset.code,
                asset.name,
                asset.market.code,
                price?.close?.toNullableDouble(),
                price?.changePercent?.toNullableDouble(),
                portfolioBucket?.irr?.toNullableDouble(),
                if (portfolioBucket == null) 0.0 else portfolioBucket.weight?.toDouble(),
                asset.category,
                position.dateValues.opened?.toString(),
                position.dateValues.last?.toString(),
                position.dateValues.lastDividend?.toString()
            )
        val closedCol: List<Any?> = if (includeClosed) listOf(position.isClosed()) else emptyList()
        return base + closedCol
    }
}

private const val DAY_CHANGE_SCALE = 6

private fun BigDecimal?.toNullableDouble(): Double? = this?.toDouble()