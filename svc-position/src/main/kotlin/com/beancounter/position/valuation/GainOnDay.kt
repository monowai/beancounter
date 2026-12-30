package com.beancounter.position.valuation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.knownIn
import com.beancounter.common.model.leavesOutDebt
import com.beancounter.common.model.withKnownChange
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.sumKnown
import java.math.BigDecimal

private val cashUtils = CashUtils()

/**
 * The change on day of every holding in [bucket], summed, without those whose value is not known or whose
 * change is not; cash has none. Null when that of a holding that counts is not known, or when all that is held
 * is left out, unless something was sold out of on the day or gained something. The one definition behind the
 * published portfolio figure and the net-worth headline.
 */
fun Positions.gainOnDay(bucket: Position.In): BigDecimal? = positions.values.gainOnDay(bucket)

/** As [Positions.gainOnDay], of these holdings alone. */
fun Collection<Position>.gainOnDay(bucket: Position.In): BigDecimal? {
    val counted =
        this
            .filterNot { cashUtils.isCash(it.asset) }
            .knownIn(bucket)
            .withKnownChange(bucket)
    val gain = { holding: Position -> holding.getMoneyValues(bucket).gainOnDay }
    return counted.sumOfHeld(gain)
        ?: counted.counted
            .filter { it.isDealtOnDay || gain(it)?.signum() != 0 }
            .takeIf { it.isNotEmpty() }
            ?.map(gain)
            ?.sumKnown()
}

/**
 * What the holdings that [gainOnDay] counts are worth now, and the cash beside them, see [Totals.gainOnDayValue].
 * Null when a debt is left out.
 */
fun Positions.gainOnDayValue(bucket: Position.In): BigDecimal? = positions.values.gainOnDayValue(bucket)

/** As [Positions.gainOnDayValue], of these holdings alone. */
fun Collection<Position>.gainOnDayValue(bucket: Position.In): BigDecimal? {
    val known = knownIn(bucket)
    if (known.leftOut.leavesOutDebt()) return null
    // What was sold out of is worth nothing now.
    return known.withKnownChange(bucket).total ?: BigDecimal.ZERO.takeIf { gainOnDay(bucket) != null }
}