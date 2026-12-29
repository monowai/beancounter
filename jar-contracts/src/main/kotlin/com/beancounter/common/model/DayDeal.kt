package com.beancounter.common.model

import java.math.BigDecimal
import java.time.LocalDate

/**
 * Units of a holding bought or moved in on a day, negative when sold or moved out.
 *
 * @param paid what they cost in the holding's trade currency, negative when it is what they fetched;
 *   null when that is not known. Units moved without money are worth what the market says: only what those
 *   moved out were stated to be worth is here, for a day without a price
 */
data class DayDeal(
    val date: LocalDate,
    val units: BigDecimal,
    val paid: BigDecimal?,
    /** Whether it is the change that stating a balance made, of which [paid] was paid in. */
    val isRestated: Boolean = false,
    /** Whether the units moved without money. */
    val isInKind: Boolean = false,
    /** Whether the balance stated is what was left of an account that was emptied that same day. */
    val isLeftover: Boolean = false
) {
    /** Whether the balance stated was of an account held before: it was then not all paid in on the day. */
    val isMixed: Boolean get() = isRestated && (isLeftover || paid?.compareTo(units) != 0)
}