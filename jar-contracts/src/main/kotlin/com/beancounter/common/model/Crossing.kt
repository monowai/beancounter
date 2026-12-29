package com.beancounter.common.model

import java.math.BigDecimal
import java.time.LocalDate

/** What one entry on [asset] moved across the edge of a portfolio on [date]: money, or units without any. */
data class Crossing(
    val asset: Asset,
    val date: LocalDate,
    /** In the portfolio's currency, negative when it left. Null while it is not known. */
    val money: BigDecimal?,
    /** Whether it came in, unless it takes back an earlier entry. */
    val isIn: Boolean,
    /** Units that moved without money, negative when they left: what they are worth that day is [money]. */
    val units: BigDecimal? = null,
    /** Whether a balance changed by an amount of which nobody said what was paid in or out. */
    val isUnsaid: Boolean = false,
    /** The trade that a funding portfolio paid for or was paid by: its other half is where the trade is. */
    val funds: String? = null,
    /** The rate from the holding's currency into the portfolio's that the entry states, if it does. */
    val statedRate: BigDecimal? = null
) {
    /** Whether units moved that no price says the worth of. */
    val isUnpriced: Boolean get() = units != null && money == null
}

/** Keeps [crossing] when it is of the last day there is one. */
fun Positions.recordCrossing(crossing: Crossing) {
    val all = crossings + crossing
    val last = all.maxOf { it.date }
    crossings = all.filter { it.date == last }
}