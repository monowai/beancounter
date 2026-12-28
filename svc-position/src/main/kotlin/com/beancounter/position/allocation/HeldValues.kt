package com.beancounter.position.allocation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import java.math.BigDecimal

/**
 * What each holding is worth in [view], null for one whose value is not known. Those worth nothing are left out,
 * and what is owed counts against the rest.
 */
internal fun Positions.valuesIn(view: Position.In): List<Pair<Position, BigDecimal?>> =
    positions.values
        .mapNotNull { position -> position.moneyValues[view]?.let { position to it.marketValue } }
        .filter { (_, value) -> value == null || value.signum() != 0 }