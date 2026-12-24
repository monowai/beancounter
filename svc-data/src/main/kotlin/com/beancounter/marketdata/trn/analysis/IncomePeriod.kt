package com.beancounter.marketdata.trn.analysis

import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.time.YearMonth

/** The days an income report covers, both included: [months] whole months of income. */
data class IncomePeriod(
    val start: LocalDate,
    val end: LocalDate,
    val months: Int
) {
    init {
        require(months in 1..MAX_MONTHS) { "months must be from 1 to $MAX_MONTHS, was $months" }
    }

    /** Every calendar month touched: one more than [months] when the period starts part way through one. */
    val calendarMonths: List<YearMonth>
        get() =
            generateSequence(YearMonth.from(start)) { it.plusMonths(1) }
                .takeWhile { it <= YearMonth.from(end) }
                .toList()

    companion object {
        /** Fifty years: past any real history, and a bound on the size of a report. */
        const val MAX_MONTHS = 600

        /**
         * The [months] months up to and including [end]. Counted from the day after it, so a period
         * ending on the last of a month starts on the first of one, however long either month is.
         */
        fun ending(
            end: LocalDate,
            months: Int
        ) = IncomePeriod(end.plusDays(1).minusMonths(months.toLong()), end, months)
    }
}

/** The period a caller asks an income report for. */
data class IncomeWindow(
    @field:Schema(
        description = "Number of months to include, up to ${IncomePeriod.MAX_MONTHS}.",
        example = "12",
        defaultValue = "12"
    )
    val months: Int = 12,
    @field:Schema(
        type = "string",
        description = "End month in YYYY-MM format. Defaults to the current month.",
        example = "2024-12"
    )
    val endMonth: YearMonth? = null,
    @field:Schema(
        description =
            "Count the months back from today, day for day, instead of whole calendar months. " +
                "'endMonth' is then ignored.",
        example = "false",
        defaultValue = "false"
    )
    val toDate: Boolean = false
) {
    fun period(today: LocalDate): IncomePeriod {
        val end =
            if (toDate) {
                today
            } else {
                (endMonth ?: YearMonth.from(today)).atEndOfMonth()
            }
        return IncomePeriod.ending(end, months)
    }
}