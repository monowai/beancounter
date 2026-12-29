package com.beancounter.position.allocation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.isHeldIn
import java.math.BigDecimal

/**
 * What each holding is worth in [view], null for one whose value is not known. What is no longer held
 * is left out, and what is owed counts against the rest.
 */
internal fun Positions.valuesIn(view: Position.In): List<Pair<Position, BigDecimal?>> =
    positions.values
        .mapNotNull { position -> position.moneyValues[view]?.let { position to it.marketValue } }
        .filter { (position, _) -> position.isHeldIn(view) }