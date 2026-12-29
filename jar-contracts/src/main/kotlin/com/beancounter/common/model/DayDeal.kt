package com.beancounter.common.model

import java.math.BigDecimal
import java.time.LocalDate

/**
 * Units of a holding bought on a day, negative when sold.
 *
 * @param paid what they cost in the holding's trade currency, negative when it is what they fetched;
 *   null when that is not known
 */
data class DayDeal(
    val date: LocalDate,
    val units: BigDecimal,
    val paid: BigDecimal?,
    /** Whether it is the change that stating a balance made, of which [paid] was paid in. */
    val isRestated: Boolean = false
)