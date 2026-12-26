package com.beancounter.agent.statement

import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale

/** The dates a statement prints, as whole dates. */
object StatementDates {
    private val NAMED = Format("d MMM uuuu", "d MMM")
    private val DAY_FIRST = Format("d/M/uuuu", "d/M")
    private val MONTH_FIRST = Format("M/d/uuuu", "M/d")
    private val SEPARATOR = Regex("[.-]")

    /**
     * [printed] as a whole date: as it is when it carries its year, else in [statementDate]'s
     * year, or the year before when its month comes after the statement's month (a December
     * line on a January statement). Null when it is neither.
     */
    fun named(
        printed: String,
        statementDate: LocalDate?
    ): LocalDate? = parsed { LocalDate.parse(printed) } ?: NAMED.date(printed, statementDate)

    /**
     * Each of a statement's [printed] dates, one in figures (15/10/2026) included. Figures are
     * read day first, or all month first when one of them can only be that.
     */
    fun all(
        printed: List<String?>,
        statementDate: LocalDate?
    ): List<LocalDate?> {
        val dates = printed.map { text -> text?.trim()?.let { named(it, statementDate) } }
        val figures =
            printed.mapIndexedNotNull { i, text -> text?.takeIf { dates[i] == null }?.trim()?.replace(SEPARATOR, "/") }
        val monthFirst =
            figures.any {
                DAY_FIRST.date(it, statementDate) == null &&
                    MONTH_FIRST.date(it, statementDate) != null
            }
        val format = if (monthFirst) MONTH_FIRST else DAY_FIRST
        return printed.mapIndexed { i, text ->
            dates[i] ?: text?.trim()?.replace(SEPARATOR, "/")?.let { format.date(it, statementDate) }
        }
    }

    private class Format(
        whole: String,
        dayMonth: String
    ) {
        private val whole = formatter(whole)
        private val dayMonth = formatter(dayMonth)

        fun date(
            printed: String,
            statementDate: LocalDate?
        ): LocalDate? =
            parsed { LocalDate.parse(printed, whole) }
                ?: statementDate?.let { statement ->
                    parsed { MonthDay.parse(printed, dayMonth) }?.let {
                        it.atYear(if (it.month > statement.month) statement.year - 1 else statement.year)
                    }
                }

        private fun formatter(pattern: String): DateTimeFormatter =
            DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern).toFormatter(Locale.ENGLISH)
    }

    private fun <T> parsed(parse: () -> T): T? =
        try {
            parse()
        } catch (_: DateTimeParseException) {
            null
        }
}

/**
 * The date heading a statement's lines sit under, followed line by line and page by page: a line
 * printed with no date has the last one printed before it.
 */
internal class DateHeading {
    private var last: String? = null

    /** The date of a line printed with [printed], or with none. */
    fun lineDate(printed: String?): String? = if (printed.isNullOrBlank()) last else printed.also { last = it }

    /** Ends a page whose last date heading is [lastDate], when it prints one. */
    fun endPage(lastDate: String?) {
        last = lastDate ?: last
    }
}