package com.beancounter.position.marketvalue

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.plusKnown
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Compute a gain from supplied arguments
 */
@Service
class Gains {
    /**
     * Compute various gain buckets.
     */
    fun value(
        total: BigDecimal,
        moneyValues: MoneyValues
    ) {
        moneyValues.unrealisedGain =
            if (total.signum() != 0) {
                moneyValues.marketValue minusKnown moneyValues.costValue
            } else {
                // Closed position - no unrealised gain possible
                BigDecimal.ZERO
            }
        moneyValues.totalGain =
            moneyValues.unrealisedGain plusKnown moneyValues.dividends plusKnown moneyValues.realisedGain minusKnown
            moneyValues.expenses
    }
}