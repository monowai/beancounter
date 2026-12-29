package com.beancounter.position.valuation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.knownIn
import com.beancounter.common.model.leavesOutDebt
import com.beancounter.common.model.withKnownChange
import com.beancounter.common.utils.CashUtils
import java.math.BigDecimal

private val cashUtils = CashUtils()

/**
 * The change on day of every holding in [bucket], summed, without those whose value is not known
 * or was restated that day; cash has
 * none. Null when that of a holding that counts is not known. The one definition behind the published
 * portfolio figure and the net-worth headline.
 */
fun Positions.gainOnDay(bucket: Position.In): BigDecimal? =
    positions.values
        .filterNot { cashUtils.isCash(it.asset) }
        .knownIn(bucket)
        .withKnownChange(bucket)
        .sumOfHeld { it.getMoneyValues(bucket).gainOnDay }

/**
 * What the holdings that [gainOnDay] counts are worth now, and the cash beside them, see [Totals.gainOnDayValue].
 * Null when a debt is left out.
 */
fun Positions.gainOnDayValue(bucket: Position.In): BigDecimal? {
    val known = positions.values.knownIn(bucket)
    return if (known.leftOut.leavesOutDebt()) null else known.withKnownChange(bucket).total
}