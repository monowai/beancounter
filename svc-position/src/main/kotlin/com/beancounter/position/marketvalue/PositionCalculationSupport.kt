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
     * The position's share, in each view, of what is known in that view. A trade total can add up several
     * currencies: the share is then that of the base view. Null when the total is zero or less: nothing is a
     * share of that.
     */
    fun assignWeights(
        moneyValuesGroup: MoneyValuesGroup,
        positions: Positions
    ) {
        val (trade, base, portfolio) = moneyValuesGroup
        base.weight = base.weightIn(positions.totals[Position.In.BASE])
        portfolio.weight = portfolio.weightIn(positions.totals[Position.In.PORTFOLIO])
        trade.weight =
            if (positions.isMixedCurrencies) base.weight else trade.weightIn(positions.totals[Position.In.TRADE])
    }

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