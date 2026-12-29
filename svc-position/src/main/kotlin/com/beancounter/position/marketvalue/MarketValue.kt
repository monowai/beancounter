package com.beancounter.position.marketvalue

import com.beancounter.common.model.Currency
import com.beancounter.common.model.DayDeal
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.PriceData
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.performance.TwrBoundary
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What the price moved by on its day. bc-data gives no previous close as zero: the move is then not
 * known. An asset off the market moves only when its owner values it again.
 */
private fun MarketData.changeOnDay(): BigDecimal? =
    when {
        previousClose.signum() != 0 -> close.subtract(previousClose)
        asset.market.code == TwrBoundary.PRIVATE_MARKET -> BigDecimal.ZERO
        else -> null
    }

/** The price of a private asset is of the day its owner last valued it, however long ago. */
private val MarketData.isPrivate get() = asset.market.code == TwrBoundary.PRIVATE_MARKET

/** Whether the price is from too long before [asAt] to be the price of that day. */
private fun MarketData.isTooOldFor(asAt: LocalDate) =
    !isPrivate && priceDate < asAt.minusDays(DateUtils.MAX_CARRIED_DAYS)

/** The price before this one, as far as it says anything of [asAt]. */
private fun MarketData.previousPriceFor(asAt: LocalDate): BigDecimal? =
    changeOnDay()?.takeUnless { isTooOldFor(asAt) }?.let { close.subtract(it) }

/**
 * What [position] gained on the day of this price. Units dealt in since are measured from the price paid
 * or to the price they fetched, those moved in from this one, and those moved out or held before from the
 * previous close. Null when that is not known.
 */
private fun MarketData.gainOnDay(
    position: Position,
    asAt: LocalDate
): BigDecimal? =
    when {
        isPrivate -> gainSince(asAt, position, previousPriceFor(asAt))
        !position.quantityValues.hasPosition() -> gainOfSoldOut(position, asAt)
        isTooOldFor(asAt) -> null
        else -> gainSince(priceDate, position, previousPriceFor(asAt))
    }

/** What was sold on [asAt] was worth the last price before it. What was sold long ago gained nothing since. */
private fun MarketData.gainOfSoldOut(
    position: Position,
    asAt: LocalDate
): BigDecimal? =
    when {
        position.dealsSince(asAt.minusDays(DateUtils.MAX_CARRIED_DAYS)).isEmpty() -> {
            BigDecimal.ZERO
        }
        priceDate < asAt && position.dealsSince(asAt).isNotEmpty() -> {
            gainSince(asAt, position, close.takeUnless { isTooOldFor(asAt) })
                .takeIf { position.dealsSince(asAt).none { it.isInKind && it.units.signum() > 0 } }
        }
        else -> {
            gainSince(priceDate, position, previousPriceFor(asAt))
        }
    }

private fun MarketData.gainSince(
    day: LocalDate,
    position: Position,
    priceBefore: BigDecimal?
): BigDecimal? {
    val deals = position.dealsSince(day)
    val held = position.quantityValues.getTotal()
    val before = held.subtract(deals.sumOf { it.units })
    val valueBefore = if (before.signum() == 0) BigDecimal.ZERO else priceBefore?.multiply(before)
    return close.multiply(held) minusKnown valueBefore minusKnown deals.map(::paidFor).sumKnown()
}

/**
 * What [deal] paid: units that moved without money came or went at this price. Those that left on a day after it
 * went at what they were stated to be worth, if they were.
 */
private fun MarketData.paidFor(deal: DayDeal): BigDecimal? {
    val isUnpriced = !isPrivate && deal.units.signum() < 0 && deal.date.isAfter(priceDate)
    return if (deal.isInKind && !isUnpriced) close.multiply(deal.units) else deal.paid
}

/**
 * What a holding sold out of on [asAt] gained that day, told by the money its deals moved: with a price for
 * neither day, what was held before or came in without money is not known.
 */
private fun Position.gainOnLastDay(asAt: LocalDate): BigDecimal? {
    val deals = dealsSince(asAt)
    val isKnown = deals.sumOf { it.units }.signum() == 0
    return if (isKnown) BigDecimal.ZERO minusKnown deals.map { it.paid }.sumKnown() else null
}

/** Units moved in or out were worth what those held are, at [rate] into the portfolio's currency, else the deal's. */
private fun Positions.valueMovedUnits(
    marketData: MarketData,
    rate: BigDecimal?
) {
    if (crossings.isEmpty()) return
    val key = toKey(marketData.asset)
    crossings =
        crossings.map { crossing ->
            val units = crossing.units?.takeIf { toKey(crossing.asset) == key }
            if (units == null) {
                crossing
            } else {
                crossing.copy(money = marketData.close.multiply(units) convertedAt (rate ?: crossing.statedRate))
            }
        }
}

private fun Position.dealsSince(date: LocalDate) = deals.filterNot { it.date.isBefore(date) }

/**
 * Compute the market value and accumulate gains
 */
@Service
class MarketValue(
    private val gains: Gains,
    private val cashUtils: CashUtils = CashUtils()
) {
    fun value(
        positions: Positions,
        marketData: MarketData,
        rates: Map<IsoCurrencyPair, FxRate>,
        asAt: LocalDate = marketData.priceDate
    ): Position {
        val asset = marketData.asset
        val position = positions.getOrCreate(asset)

        val isCash = cashUtils.isCash(asset)
        val tradeCurrency = position.getMoneyValues(Position.In.TRADE).currency

        // Loop through each valuation context to apply values
        contexts(positions, position).forEach { (context, currency) ->
            value(
                position,
                context,
                marketData,
                rate(tradeCurrency, currency, rates),
                isCash
            )
        }
        positions.valueMovedUnits(marketData, rate(tradeCurrency, positions.portfolio.currency, rates))
        if (!isCash) {
            val gainOnDay = marketData.gainOnDay(position, asAt)
            position.isChangeUnpriced = gainOnDay == null
            keepGainOnDay(positions, position, gainOnDay, rates)
        }

        return position
    }

    /** The change on [asAt] of [position], which nobody holds at its end and no price was found for. */
    fun valueSoldOut(
        positions: Positions,
        position: Position,
        rates: Map<IsoCurrencyPair, FxRate>,
        asAt: LocalDate
    ) {
        if (cashUtils.isCash(position.asset)) return
        val gainOnDay = position.gainOnLastDay(asAt)
        position.isChangeUnpriced = gainOnDay == null
        keepGainOnDay(positions, position, gainOnDay, rates)
    }

    private fun contexts(
        positions: Positions,
        position: Position
    ) = listOf(
        Position.In.TRADE to position.getMoneyValues(Position.In.TRADE).currency,
        Position.In.BASE to positions.portfolio.base,
        Position.In.PORTFOLIO to positions.portfolio.currency
    )

    private fun keepGainOnDay(
        positions: Positions,
        position: Position,
        gainOnDay: BigDecimal?,
        rates: Map<IsoCurrencyPair, FxRate>
    ) {
        val tradeCurrency = position.getMoneyValues(Position.In.TRADE).currency
        contexts(positions, position).forEach { (context, currency) ->
            position.getMoneyValues(context, currency).gainOnDay =
                if (gainOnDay?.signum() == 0) gainOnDay else gainOnDay convertedAt rate(tradeCurrency, currency, rates)
        }
    }

    private fun value(
        position: Position,
        positionIn: Position.In,
        mktData: MarketData,
        rate: BigDecimal?,
        isCash: Boolean
    ) {
        val total = position.quantityValues.getTotal()
        val moneyValues = position.getMoneyValues(positionIn)

        moneyValues.priceData = priceData(mktData, rate, isCash)
        // From the price as quoted: priceData's converted unit price is rounded for display.
        val marketValue = mktData.close.multiply(total) convertedAt rate
        moneyValues.marketValue = marketValue

        if (isCash) {
            moneyValues.realisedGain = BigDecimal.ZERO // Will figure this out later
            moneyValues.unrealisedGain = BigDecimal.ZERO // moneyValues.marketValue.subtract(moneyValues.costBasis)
            moneyValues.totalGain = BigDecimal.ZERO
            // moneyValues.realisedGain.add(moneyValues.unrealisedGain) // moneyValues.marketValue
            // Signed earmark, priced with the SAME close and rate as marketValue so
            // marketValue + earmarked = nominal in the same currency.
            moneyValues.earmarked = mktData.close.multiply(position.earmarkedQuantity) convertedAt rate
        } else if (mktData.asset.assetCategory.id == "POLICY" &&
            moneyValues.costBasis?.signum() == 0 &&
            moneyValues.purchases?.signum() == 0
        ) {
            // Nothing was ever recorded as paid in, so a straight MV-vs-cost calc would
            // print a phantom 100% gain. Pin cost = MV for that case only.
            moneyValues.costBasis = marketValue
            moneyValues.costValue = marketValue
            moneyValues.realisedGain = BigDecimal.ZERO
            moneyValues.unrealisedGain = BigDecimal.ZERO
            moneyValues.totalGain = BigDecimal.ZERO
        } else {
            gains.value(
                total,
                moneyValues
            )
        }
    }

    /** The price in a view's currency, without the parts that are not known. */
    private fun priceData(
        marketData: MarketData,
        rate: BigDecimal?,
        isCash: Boolean
    ): PriceData {
        val quoted = PriceData.of(marketData, rate ?: BigDecimal.ONE)
        val known =
            if (isCash || marketData.changeOnDay() != null) {
                quoted
            } else {
                quoted.copy(previousClose = null, change = null, changePercent = null)
            }
        if (rate != null) return known
        return PriceData.unknown().copy(
            priceDate = known.priceDate,
            changePercent = known.changePercent,
            volume = known.volume
        )
    }

    /** Null when the pair has no rate: what is held is then not known in [to]. */
    private fun rate(
        from: Currency,
        to: Currency,
        rates: Map<IsoCurrencyPair, FxRate>
    ): BigDecimal? = if (from.code == to.code) BigDecimal.ONE else rates[IsoCurrencyPair(from.code, to.code)]?.rate
}