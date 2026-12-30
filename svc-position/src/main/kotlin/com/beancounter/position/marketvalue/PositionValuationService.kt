package com.beancounter.position.marketvalue

import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.KnownPart
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.LeftOut.Reason.NO_COST
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.PriceData
import com.beancounter.common.model.Totals
import com.beancounter.common.model.isBlankIn
import com.beancounter.common.model.knownIn
import com.beancounter.common.model.merged
import com.beancounter.common.model.withKnownChange
import com.beancounter.common.model.withKnownCost
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.irr.PooledReturns
import com.beancounter.position.irr.PositionIrr
import com.beancounter.position.valuation.gainOnDay
import com.beancounter.position.valuation.gainOnDayValue
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

private fun Positions.totalsFor(key: Position.In): Totals = requireNotNull(totals[key]) { "Missing totals for $key" }

private fun Positions.heldWithoutPrice(prices: PriceResponse): List<Asset> =
    withoutPrice(prices).filter { it.isHeld }.map { it.asset }

private fun Positions.soldOutWithoutPrice(prices: PriceResponse): List<Position> =
    withoutPrice(prices).filterNot { it.quantityValues.hasPosition() }

private fun Positions.withoutPrice(prices: PriceResponse): List<Position> {
    val priced = prices.data.map { toKey(it.asset) }.toSet()
    return positions.values.filterNot { toKey(it.asset) in priced }
}

/** What needs the price of one of [assets] is not known: an earlier or empty value never stands in for it. */
private fun Positions.forgetValues(assets: List<Asset>) {
    assets.map(::getOrCreate).forEach { position ->
        position.moneyValues.values.forEach { it.priceData = PriceData.unknown() }
        if (position.quantityValues.hasPosition()) position.forgetValue()
    }
}

private fun Position.forgetValue() {
    val isCash = CashUtils().isCash(asset)
    moneyValues.values.forEach { values ->
        values.marketValue = null
        if (!isCash) values.gainOnDay = null
    }
}

/** The change on the day of a holding whose balance was stated on it is not known; see [Position.restatedOnDay]. */
private fun Position.forgetChangeWhenRestatedOn(date: LocalDate) {
    restatedOnDay = deals.any { it.date == date && it.isMixed }
    if (restatedOnDay) moneyValues.values.forEach { it.gainOnDay = null }
}

/**
 * What was earned, by what has no value too: it came at the rate of its own day, so it needs no price. That there
 * was none is known of cash when it is all that is held. Beside holdings with an income that is not known, it says
 * nothing of them.
 */
private fun income(
    all: KnownPart<Position>,
    investments: KnownPart<Position>,
    cash: KnownPart<Position>,
    dividends: (Position) -> BigDecimal?
): BigDecimal? {
    val known =
        all.parts
            .mapNotNull(dividends)
            .takeIf { it.isNotEmpty() }
            ?.sumKnown()
    val isCashAlone = investments.isEmpty && cash.parts.all { dividends(it)?.signum() == 0 }
    return when {
        isCashAlone -> BigDecimal.ZERO
        known?.signum() == 0 && investments.parts.all { dividends(it) == null } -> null
        else -> known
    }
}

/**
 * Value the positions.
 */
@Service
class PositionValuationService(
    private val marketValue: MarketValue,
    private val gains: Gains,
    private val dateUtils: DateUtils,
    private val positionIrr: PositionIrr,
    private val valuationDataSource: ValuationDataSource,
    private val calculationSupport: PositionCalculationSupport
) {
    private val cashUtils = CashUtils()
    private val pooledReturns = PooledReturns(positionIrr)
    private val logger = LoggerFactory.getLogger(PositionValuationService::class.java)

    /** [live] values at live (delayed) quotes while each market is in session. */
    fun value(
        positions: Positions,
        assets: Collection<AssetInput>,
        live: Boolean = false
    ): Positions {
        if (assets.isEmpty()) {
            return positions // Nothing to value
        }
        logger.trace(
            "Requesting valuation positions: {}, code: {}, asAt: {}...",
            positions.positions.size,
            positions.portfolio.code,
            positions.asAt
        )

        val (priceResponse, fxResponse, classifications) =
            runBlockingTraced {
                valuationDataSource.read(positions, live = live)
            }

        val tradeCurrency = tradeCurrency(positions)
        val asAtDate = dateUtils.getDate(positions.asAt)
        positions.crossings = positions.crossings.filter { it.date == asAtDate }
        positions.forgetValues(positions.heldWithoutPrice(priceResponse))
        // Calculate market values only if we have prices
        // For sold-out positions (zero quantity), prices are filtered out but we still need
        // to calculate gains from realized gains and historical cash flows
        if (priceResponse.data.isNotEmpty()) {
            priceResponse.data.forEach { marketValue.value(positions, it, fxResponse.data.rates, asAtDate) }
        } else {
            logger.debug(
                "No prices found on date {} - calculating gains from realized values only",
                positions.asAt
            )
        }

        positions.soldOutWithoutPrice(priceResponse).forEach {
            marketValue.valueSoldOut(positions, it, fxResponse.data.rates, asAtDate)
        }
        positions.positions.values.forEach {
            it.forgetChangeWhenRestatedOn(asAtDate)
            it.isDealtOnDay = it.deals.any { deal -> deal.date == asAtDate }
            // Nothing reads them once it is valued, and what is valued can be cached.
            it.deals.clear()
        }

        // Ensure gains are calculated for ALL positions, including those without market data
        // (e.g., closed positions where quantity = 0)
        calculateGainsForAllPositions(positions)

        positions.setTotal(Position.In.BASE, total(positions, Position.In.BASE, positions.portfolio.base))
        positions.setTotal(Position.In.PORTFOLIO, total(positions, Position.In.PORTFOLIO, positions.portfolio.currency))
        // TRADE totals can mix trade currencies, so they carry no change on day.
        positions.setTotal(
            Position.In.TRADE,
            total(positions, Position.In.TRADE, tradeCurrency).copy(gainOnDay = BigDecimal.ZERO)
        )
        weightsAndGains(positions)
        totalReturns(positions)
        classify(positions, classifications)
        positions.groupReturnsFrom { pooledReturns.byGroup(positions) }

        logger.trace(
            "Completed valuation of {} positions.",
            positions.positions.size
        )
        return positions
    }

    /**
     * Applies sector/industry from svc-data. Cash assets are always the "Cash" sector.
     * A failed classification read arrives empty, so positions just lack the data.
     */
    private fun classify(
        positions: Positions,
        classifications: BulkClassificationResponse
    ) {
        positions.positions.values.forEach { position ->
            if (position.asset.effectiveReportCategory == AssetCategory.REPORT_CASH) {
                position.asset.sector = AssetCategory.REPORT_CASH
            } else {
                classifications.data[position.asset.id]?.let { classification ->
                    position.asset.sector = classification.sector
                    position.asset.industry = classification.industry
                }
            }
        }
    }

    /**
     * Each total's IRR pools every holding's cash flows in that total's currency. Trade values in
     * different currencies cannot be added, so a mixed-currency TRADE total is the base total.
     */
    private fun totalReturns(positions: Positions) {
        pooledReturns.total(positions)
        if (positions.isMixedCurrencies) {
            val base = positions.totalsFor(Position.In.BASE)
            positions.setTotal(Position.In.TRADE, base.copy(gainOnDay = BigDecimal.ZERO))
        }
    }

    private fun tradeCurrency(positions: Positions): Currency =
        if (positions.isMixedCurrencies) {
            positions.portfolio.base
        } else {
            // Use the position's actual trade currency, not market.currency
            // This handles PRIVATE market assets (bank accounts) that have their own currency
            positions.positions.values
                .firstOrNull()
                ?.moneyValues
                ?.get(Position.In.TRADE)
                ?.currency ?: positions.portfolio.base
        }

    /**
     * Calculates gains (unrealisedGain and totalGain) for all positions.
     *
     * This ensures that positions without market data (e.g., closed positions with quantity=0)
     * have their totalGain correctly calculated as: unrealisedGain + dividends + realisedGain - expenses.
     *
     * For positions that already went through MarketValue.value() -> Gains.value(),
     * this will recalculate with the same formula, producing the same result.
     */
    private fun calculateGainsForAllPositions(positions: Positions) {
        for (position in positions.positions.values) {
            if (!cashUtils.isCash(position.asset)) {
                val quantity = position.quantityValues.getTotal()
                for (moneyValues in position.moneyValues.values) {
                    gains.value(quantity, moneyValues)
                }
            }
        }
    }

    /** What [positions] come to in [view], which is in [currency]. */
    private fun total(
        positions: Positions,
        view: Position.In,
        currency: Currency
    ): Totals {
        positions.positions.values.forEach { it.getMoneyValues(view, currency) }
        val holdings = positions.positions.values.filterNot { it.isBlankIn(view) }
        val (cash, investments) =
            holdings.partition { cashUtils.isCash(it.asset) }.let { (cash, others) ->
                cash.knownIn(view) to others.knownIn(view)
            }
        val all = holdings.knownIn(view)
        val measured = investments.withKnownCost(view)
        val dividends = { holding: Position -> holding.getMoneyValues(view).dividends }
        return Totals(
            currency,
            marketValue = all.total,
            // What was paid in is known without what came back, which the gain needs too.
            purchases =
                investments.sumOfKnown { holding ->
                    holding.getMoneyValues(view).takeIf(MoneyValues::isPaidInKnown)?.purchases
                },
            sales = investments.sumOfKnown { it.getMoneyValues(view).sales },
            cash = cash.total,
            income = income(all, investments, cash, dividends),
            gain = measured.sum { it.getMoneyValues(view).totalGain },
            gainOnDay = positions.gainOnDay(view),
            gainOnDayValue = positions.gainOnDayValue(view),
            leftOut =
                (
                    all.leftOut + measured.leftOut + investments.withKnownChange(view).leftOut +
                        cash.counted.filter { dividends(it) == null }.map { LeftOut.of(it.asset, NO_COST) }
                ).merged()
        )
    }

    private fun weightsAndGains(positions: Positions) {
        val asAtDate = dateUtils.getDate(positions.asAt)

        for (position in positions.positions.values) {
            val positionContext = PositionContext(position, positions, asAtDate)
            processPositionWeightsAndGains(positionContext)
        }
    }

    private fun processPositionWeightsAndGains(positionContext: PositionContext) {
        val tradeMoneyValues = calculationSupport.calculateTradeMoneyValues(positionContext.position)
        val baseMoneyValues =
            calculationSupport.calculateBaseMoneyValues(
                positionContext.position,
                positionContext.positions.portfolio.base
            )
        val portfolioMoneyValues =
            calculationSupport.calculatePortfolioMoneyValues(
                positionContext.position,
                positionContext.positions.portfolio.currency
            )

        val moneyValuesGroup = MoneyValuesGroup(tradeMoneyValues, baseMoneyValues, portfolioMoneyValues)
        calculationSupport.assignWeights(moneyValuesGroup, positionContext.positions)

        if (!cashUtils.isCash(positionContext.position.asset)) {
            processNonCashPosition(positionContext, moneyValuesGroup)
        }
    }

    private fun processNonCashPosition(
        positionContext: PositionContext,
        moneyValuesGroup: MoneyValuesGroup
    ) {
        val position = positionContext.position
        val irrs = mutableMapOf<String, HoldingIrr>()
        listOf(
            Position.In.TRADE to moneyValuesGroup.tradeMoneyValues,
            Position.In.BASE to moneyValuesGroup.baseMoneyValues,
            Position.In.PORTFOLIO to moneyValuesGroup.portfolioMoneyValues
        ).forEach { (bucket, moneyValues) ->
            val roi = calculationSupport.calculateRoi(moneyValues)
            val irr =
                irrs.getOrPut(position.getMoneyValues(bucket).currency.code) {
                    holdingIrr(position, bucket, positionContext.asAtDate)
                }
            moneyValues.lifetimeIrr = irr.lifetime
            calculationSupport.recordReturns(moneyValues, roi, irr.current)
        }
    }

    private fun holdingIrr(
        position: Position,
        bucket: Position.In,
        asAtDate: LocalDate
    ): HoldingIrr {
        position.cashFlowsIn(bucket).add(position, asAtDate, bucket)
        val isWorthUnknown =
            position.quantityValues.hasPosition() && position.getMoneyValues(bucket).marketValue == null
        if (isWorthUnknown) return HoldingIrr(current = null, lifetime = null)
        val current = positionIrr.ofPosition(position, bucket)
        val heldOnce = position.cashFlowsIn(bucket).closedCycles.isEmpty()
        return HoldingIrr(current, lifetime = if (heldOnce) current else positionIrr.lifetime(position, bucket))
    }

    /** One holding's IRR in one currency: of the current holding, and of every time it was held. */
    private class HoldingIrr(
        val current: BigDecimal?,
        val lifetime: BigDecimal?
    )
}