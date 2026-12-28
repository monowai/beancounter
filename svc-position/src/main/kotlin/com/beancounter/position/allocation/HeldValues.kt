package com.beancounter.position.allocation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.MathUtils.Companion.HUNDRED
import com.beancounter.common.utils.bothKnown
import java.math.BigDecimal
import java.math.RoundingMode

private const val RATIO_SCALE = 4

/** What each holding is worth in [view], null for one whose value is not known. Those worth nothing are left out. */
internal fun Positions.valuesIn(view: Position.In): List<Pair<Position, BigDecimal?>> =
    positions.values
        .mapNotNull { position -> position.moneyValues[view]?.let { position to it.marketValue } }
        .filter { (_, value) -> value == null || value.signum() > 0 }

/** [value] in percentage points of [total]. Null when either is not known. */
internal fun shareOf(
    total: BigDecimal?,
    value: BigDecimal?
): BigDecimal? =
    bothKnown(value, total) { part, whole ->
        part
            .divide(whole, RATIO_SCALE, RoundingMode.HALF_UP)
            .multiply(HUNDRED)
            .setScale(2, RoundingMode.HALF_UP)
    }