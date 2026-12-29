package com.beancounter.position.marketvalue

import com.beancounter.common.model.Currency
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.utils.PercentUtils
import com.beancounter.common.utils.bothKnown
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Data class to group money values for different currency contexts.
 */
data class MoneyValuesGroup(
    val tradeMoneyValues: MoneyValues,
    val baseMoneyValues: MoneyValues,
    val portfolioMoneyValues: MoneyValues
)

/**
 * Data class to group position context information.
 */
data class PositionContext(
    val position: Position,
    val positions: Positions,
    val asAtDate: LocalDate
)

/**
 * Support class for position calculations, separating calculation logic from processing logic.
 */
@Component
class PositionCalculationSupport {
    private val percentUtils = PercentUtils()
    private val roiCalculator = RoiCalculator()

    /**
     * The position's money values in the asset's own trade currency.
     */
    fun calculateTradeMoneyValues(position: Position): MoneyValues =
        position.getMoneyValues(Position.In.TRADE, position.asset.market.currency)

    /**
     * The position's money values in the owner's base currency.
     */
    fun calculateBaseMoneyValues(
        position: Position,
        baseCurrency: Currency
    ): MoneyValues = position.getMoneyValues(Position.In.BASE, baseCurrency)

    /**
     * The position's money values in the portfolio's reporting currency.
     */
    fun calculatePortfolioMoneyValues(
        position: Position,
        portfolioCurrency: Currency
    ): MoneyValues = position.getMoneyValues(Position.In.PORTFOLIO, portfolioCurrency)

    /**
     * The position's share of what is known, the same number in every view: it is worked out once, in base, as
     * a share has no currency. A view that leaves out other holdings than the base view does, cash included,
     * for want of an exchange rate has shares of its own total instead, so that they still add up to all of it.
     * A trade total can add up several currencies, which nothing is a share of; without a share in base either,
     * it serves when all that is worth anything is in one. Null when the total is zero or
     * less: nothing is a share of that.
     */
    fun assignWeights(
        moneyValuesGroup: MoneyValuesGroup,
        positions: Positions
    ) {
        val (trade, base, portfolio) = moneyValuesGroup
        val baseTotals = positions.totals[Position.In.BASE]
        val inBase = base.weightIn(baseTotals)

        fun MoneyValues.weigh(totals: Totals?) {
            weight = if (totals.withoutValue() == baseTotals.withoutValue()) inBase else weightIn(totals)
        }
        base.weight = inBase
        portfolio.weigh(positions.totals[Position.In.PORTFOLIO])
        val isMixed = positions.isMixedCurrencies && (inBase != null || !positions.isWorthOneCurrency())
        if (isMixed) trade.weight = inBase else trade.weigh(positions.totals[Position.In.TRADE])
    }

    private fun Positions.isWorthOneCurrency(): Boolean =
        positions.values
            .mapNotNull { it.moneyValues[Position.In.TRADE] }
            .filter { it.marketValue?.signum() != 0 }
            .distinctBy { it.currency.code }
            .size == 1

    private fun Totals?.withoutValue(): Set<String> =
        this
            ?.leftOut
            .orEmpty()
            .filter { it.reason.hidesValue }
            .map { it.assetId }
            .toSet()

    private fun MoneyValues.weightIn(totals: Totals?): BigDecimal? =
        bothKnown(marketValue, totals?.marketValue) { value, total ->
            total.takeIf { it.signum() > 0 }?.let { percentUtils.percent(value, it) }
        }

    /**
     * Calculates ROI for a given money values object.
     */
    fun calculateRoi(moneyValues: MoneyValues): BigDecimal? = roiCalculator.calculateROI(moneyValues)

    /**
     * Calculates ROI for portfolio totals by creating a MoneyValues object from the totals.
     */
    fun calculatePortfolioRoi(totals: Totals): BigDecimal? {
        // Create a MoneyValues object from totals for ROI calculation
        val moneyValues =
            MoneyValues(currency = totals.currency).apply {
                marketValue = totals.marketValue
                purchases = totals.purchases
                sales = totals.sales
                totalGain = totals.gain
            }
        return roiCalculator.calculateROI(moneyValues)
    }

    /** Records a holding's [roi] and [irr] in one view. */
    fun recordReturns(
        moneyValues: MoneyValues,
        roi: BigDecimal?,
        irr: BigDecimal?
    ) {
        moneyValues.roi = roi
        moneyValues.irr = irr
    }
}