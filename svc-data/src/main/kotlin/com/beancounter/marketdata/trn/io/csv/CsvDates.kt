package com.beancounter.marketdata.trn.io.csv

import java.time.LocalDate

/** Reads the dates of a user's CSV as bc-view's `csvMapping.ts` does. */
internal object CsvDates {
    private val DATE_PARTS = Regex("[-/.]")
    private const val MONTHS_IN_YEAR = 12
    private const val YEAR_DIGITS = 4
    private const val EARLIEST_YEAR = 1900
    private const val DATE_PART_COUNT = 3

    /**
     * The date format the whole column proves, read from every value rather than a sample: a
     * four-digit first part is ISO, a first part above 12 is day-first, a second part above 12
     * is month-first. Dates that fit both day-first and month-first prove nothing.
     */
    fun inferDateFormat(values: List<String>): DateEvidence {
        val dates = values.map { it.trim() }.filter { it.isNotEmpty() }
        if (dates.isEmpty()) return DateEvidence.None
        val iso = dates.firstOrNull { it.split(DATE_PARTS)[0].length == YEAR_DIGITS }
        val dayFirst = dates.firstOrNull { kindOf(it) == CsvDateFormat.DAY_FIRST }
        val monthFirst = dates.firstOrNull { kindOf(it) == CsvDateFormat.MONTH_FIRST }
        return when {
            dayFirst != null && monthFirst != null -> DateEvidence.Conflict(dayFirst, monthFirst)
            iso != null -> DateEvidence.Proven(CsvDateFormat.ISO, iso)
            dayFirst != null -> DateEvidence.Proven(CsvDateFormat.DAY_FIRST, dayFirst)
            monthFirst != null -> DateEvidence.Proven(CsvDateFormat.MONTH_FIRST, monthFirst)
            else -> DateEvidence.Ambiguous
        }
    }

    /** The format one date proves on its own; null when it fits more than one. */
    private fun kindOf(date: String): CsvDateFormat? {
        val parts = date.split(DATE_PARTS)
        return when {
            parts[0].length == YEAR_DIGITS -> CsvDateFormat.ISO
            isAboveMonths(parts[0]) -> CsvDateFormat.DAY_FIRST
            isAboveMonths(parts.getOrNull(1)) -> CsvDateFormat.MONTH_FIRST
            else -> null
        }
    }

    /** JavaScript's `Number(part) > 12`: a part that is not a number is not above it. */
    private fun isAboveMonths(part: String?): Boolean = (part?.trim()?.toDoubleOrNull() ?: 0.0) > MONTHS_IN_YEAR

    /** yyyy-mm-dd for a real calendar date in [format], else null. */
    fun readDate(
        value: String,
        format: CsvDateFormat
    ): String? {
        val parts = value.trim().split(DATE_PARTS).map { it.trim().toIntOrNull() }
        val numbers = parts.filterNotNull()
        if (parts.size != DATE_PART_COUNT || numbers.size != DATE_PART_COUNT) return null
        val (year, month, day) =
            when (format) {
                CsvDateFormat.ISO -> numbers
                CsvDateFormat.DAY_FIRST -> listOf(numbers[2], numbers[1], numbers[0])
                CsvDateFormat.MONTH_FIRST -> listOf(numbers[2], numbers[0], numbers[1])
            }
        return runCatching { LocalDate.of(year, month, day) }
            .getOrNull()
            ?.takeIf { year >= EARLIEST_YEAR }
            ?.toString()
    }
}