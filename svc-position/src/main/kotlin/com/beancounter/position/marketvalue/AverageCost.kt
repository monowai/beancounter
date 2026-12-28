package com.beancounter.position.marketvalue

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.MathContext

/**
 * Compute the cost using a simple average.
 */
@Service
class AverageCost {
    /**
     * Unit cost calculator.
     *
     * @param costBasis accumulation of all trn values that affect cost
     * @param total     current quantity
     * @return unit cost; null when the cost is not known
     */
    fun value(
        costBasis: BigDecimal?,
        total: BigDecimal?
    ): BigDecimal? {
        if (total == null || total.signum() == 0) {
            return BigDecimal.ZERO
        }
        if (costBasis?.signum() == 0) {
            return BigDecimal.ZERO
        }
        return costBasis?.divide(total, MathContext.DECIMAL64)
    }

    /** Restates [moneyValues]' unit cost and cost value once its cost basis or [position]'s quantity moved. */
    fun restate(
        position: Position,
        moneyValues: MoneyValues
    ) {
        moneyValues.averageCost = value(moneyValues.costBasis, position.quantityValues.getTotal())
        moneyValues.costValue = getCostValue(position, moneyValues)
    }

    /** What the shares held cost: the cost basis itself, so a rounded unit cost never reaches it. */
    fun getCostValue(
        position: Position,
        moneyValues: MoneyValues
    ): BigDecimal? = if (position.quantityValues.hasPosition()) moneyValues.costBasis else BigDecimal.ZERO
}