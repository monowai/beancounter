package com.beancounter.position.marketvalue

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.plusKnown
import java.math.BigDecimal

private const val ENABLED = false

/**
 * Calculate the cost of cash with selective calculation based on transaction type.
 *
 * Cost tracking approach:
 * - FX transactions (FX_BUY): Track actual exchange cost
 * - Trade settlements (BUY/SELL): Track settlement amount as cost
 * - Simple cash (DEPOSIT/WITHDRAWAL): No cost tracking (1:1 rate)
 */
class CashCost(
    val averageCost: AverageCost = AverageCost()
) {
    /**
     * Calculate cash cost with selective tracking based on transaction type. The money counts as
     * bought when it [credits] cash, else as sold: a reversal keeps the side it takes back from.
     */
    fun value(
        moneyValues: MoneyValues,
        position: Position,
        quantity: BigDecimal,
        rate: BigDecimal?,
        credits: Boolean = quantity.signum() > 0
    ) {
        val amount = quantity convertedAt rate

        if (credits) {
            moneyValues.purchases = moneyValues.purchases plusKnown amount
        } else {
            moneyValues.sales = moneyValues.sales plusKnown amount
        }

        // Determine if cost tracking should be enabled for this transaction type
        val enableCostTracking = shouldTrackCost()

        if (enableCostTracking) {
            // Update cost basis for transactions where cost tracking makes sense
            moneyValues.costBasis = moneyValues.costBasis plusKnown amount?.abs()

            val totalQuantity = position.quantityValues.getTotal()
            if (totalQuantity.signum() != 0) {
                // Calculate average cost and cost value only if total quantity is not zero
                moneyValues.averageCost =
                    averageCost.value(
                        moneyValues.costBasis,
                        totalQuantity.abs()
                    )
                moneyValues.costValue =
                    averageCost.getCostValue(
                        position,
                        moneyValues
                    )
            } else {
                // Reset monetary values if total quantity is zero
                moneyValues.resetCosts()
            }
        } else {
            // For simple cash transactions, reset cost values to zero
            moneyValues.resetCosts()
        }
    }

    /**
     * Determine if cost tracking should be enabled for the given transaction type.
     *
     * Cost tracking approach for cash positions:
     * - FX transactions: Track actual exchange costs
     * - Trade settlements: Track settlement amounts to maintain cost basis of cash flows
     * - Simple cash movements: No cost tracking (1:1 rate)
     *
     * @return true if cost tracking should be enabled, false otherwise
     */
    private fun shouldTrackCost(): Boolean =
        // Disable cost tracking for cash to prevent double counting and inflated cost basis
        // Transactions will still have values for display purposes
        ENABLED
}