package com.beancounter.common.contracts

import com.beancounter.common.model.LeftOut
import java.math.BigDecimal

/** What [asset] earned so far, kept apart as some of it, or of what it earned in another portfolio, has no rate. */
data class IncomeApart(
    val asset: LeftOut,
    val dividends: Earned = Earned(),
    val income: Earned = Earned()
)

/** The sum of the entries that have a rate, and how many have none. */
data class Earned(
    val amount: BigDecimal = BigDecimal.ZERO,
    val unrated: Int = 0
) {
    /** This with [earned] too, which is null when its rate is not known. */
    operator fun plus(earned: BigDecimal?): Earned =
        if (earned == null) copy(unrated = unrated + 1) else copy(amount = amount.add(earned))
}