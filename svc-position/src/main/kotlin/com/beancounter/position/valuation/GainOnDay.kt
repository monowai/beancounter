package com.beancounter.position.valuation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.sumKnown
import java.math.BigDecimal

/**
 * The change on day of every position in [bucket], summed. Null when a holding's is not known;
 * cash and what is sold add zero. The one definition behind the published portfolio figure and the net-worth
 * headline.
 */
fun Positions.gainOnDay(bucket: Position.In): BigDecimal? =
    positions.values
        .mapNotNull { it.moneyValues[bucket] }
        .map { it.gainOnDay }
        .sumKnown()