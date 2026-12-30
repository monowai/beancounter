package com.beancounter.common.model

import java.time.LocalDate

/** One time that units were held, [opened] on the day they were paid for. */
data class HeldSpan(
    val opened: LocalDate,
    val from: LocalDate,
    val to: LocalDate
)

/** The time it is held now, or was until its last sell-out, that ends on [end]. Null when it never was. */
fun Position.spanTo(end: LocalDate?): HeldSpan? =
    dateValues.opened?.let { opened ->
        val from = heldFrom ?: opened
        HeldSpan(opened, from, end ?: from)
    }

/** Opens it with units that came on [day] and were paid for on [paidOn]. */
fun Position.open(
    day: LocalDate,
    paidOn: LocalDate = day
) {
    heldFrom = day
    dateValues.opened = paidOn
}