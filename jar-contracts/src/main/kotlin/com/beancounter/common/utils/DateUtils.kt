package com.beancounter.common.utils

import com.beancounter.common.accrual.DayCountConvention
import com.beancounter.common.accrual.InterestAccrual
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.Market
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.TimeZone

private val interestAccrual = InterestAccrual()

/**
 * Utility class for handling dates and times with respect to a configurable time zone.
 * This class provides various methods to work with dates including getting the current date,
 * converting dates to different formats, and comparing dates. It also includes methods to create
 * `OffsetDateTime` instances for specific times and dates.
 *
 * The default time zone can be set via the 'beancounter.zone' configuration property and defaults
 * to the system's default time zone if not specified. All date-time calculations and transformations
 * are based on this time zone unless otherwise specified.
 *
 * @property defaultZone the ID of the default time zone, which is configurable and falls back
 *                       to the system's default time zone if not set.
 * @constructor Creates a DateUtils instance initializing the time zone based on the provided or default setting.
 *
 * @author mikeh
 * @since 2019-03-12
 */

@Service
class DateUtils(
    @param:Value($$"${beancounter.zone:#{null}}")
    private val defaultZone: String = TimeZone.getDefault().id
) {
    val zoneId: ZoneId = ZoneId.of(defaultZone)

    companion object {
        const val TODAY = "today"
        const val FORMAT = "yyyy-MM-dd"

        /**
         * The longest that a price or a rate stands for the days after its own: it covers any run of weekends
         * and bank holidays in developed markets.
         */
        const val MAX_CARRIED_DAYS = 10L

        /** The zone furthest ahead of UTC: the first to reach each date. */
        val EARLIEST_ZONE: ZoneOffset = ZoneOffset.ofHours(14)

        /**
         * True when no zone has reached [date] yet. Clients send their own local date, so a
         * service judging it by its own zone refuses a same-day entry from any client ahead
         * of that zone (a UTC service and an SGT browser, for eight hours a day).
         *
         * For validating a date a user entered. Rate and price lookups keep [date], the
         * service's today: a provider only has data for a date the service has reached.
         */
        @JvmStatic
        fun isFutureEverywhere(date: LocalDate): Boolean = date.isAfter(LocalDate.now(EARLIEST_ZONE))

        /**
         * True when [date] is after today on [market]'s own clock: a trade cannot settle
         * before its market has reached its date. CASH and PRIVATE have no exchange, so
         * they take the client's date, judged by [isFutureEverywhere].
         *
         * @throws java.time.DateTimeException when the market's zone id is unknown, rather
         *   than judging its date on GMT as [Market.timezone] would.
         */
        @JvmStatic
        fun isAfterMarketToday(
            date: LocalDate,
            market: Market
        ): Boolean =
            if (market.code in CLIENT_DATED_MARKETS) {
                isFutureEverywhere(date)
            } else {
                date.isAfter(LocalDate.now(ZoneId.of(market.timezoneId)))
            }

        /** Markets with no exchange clock of their own. */
        private val CLIENT_DATED_MARKETS = setOf("CASH", AssetTraits.PRIVATE_MARKET)

        private val log = LoggerFactory.getLogger(DateUtils::class.java)
    }

    @PostConstruct
    fun logConfig() {
        log.info("beancounter.zone: $defaultZone")
    }

    /**
     * Returns the current date as a String formatted according to ISO local date (YYYY-MM-DD).
     */
    fun today(): String = LocalDate.now(zoneId).toString()

    val date: LocalDate
        get() =
            getFormattedDate(
                TODAY,
                listOf(FORMAT)
            )

    /**
     * Creates an OffsetDateTime object from the specified date and time, using UTC as the time zone.
     * Defaults to the current local time if not specified.
     * @param date the date as a string, defaulting to "today"
     * @param time the local time, defaulting to the current system time
     * @return OffsetDateTime object representing the specified date and time
     */
    fun offset(
        date: String = TODAY,
        time: LocalTime = LocalTime.now(zoneId)
    ): OffsetDateTime =
        OffsetDateTime.of(
            getFormattedDate(date),
            time,
            UTC
        )

    /**
     * Converts the specified date string to an ISO local date string using the offset method.
     * @param date the date as a string, defaulting to "today"
     * @return the local date part of the OffsetDateTime as a string
     */
    fun offsetDateString(date: String = TODAY): String = offset(date).toLocalDate().toString()

    /**
     * Parses the given date string into a LocalDate, using the provided date format or default if not specified.
     * @param inDate the date as a string, defaulting to "today"
     * @return LocalDate object representing the parsed date
     */
    fun getFormattedDate(
        inDate: String = TODAY,
        dateFormats: List<String> =
            listOf(
                "yyyy-MM-dd",
                "yyyy-MM-d",
                "yyyy-M-d"
            )
    ): LocalDate {
        if (inDate.lowercase(Locale.getDefault()) == TODAY) {
            return LocalDate.now(zoneId)
        }

        for (format in dateFormats) {
            try {
                return LocalDate.parse(
                    inDate,
                    DateTimeFormatter.ofPattern(format)
                )
            } catch (_: DateTimeParseException) {
                // Continue to the next format
            }
        }

        throw BusinessException("Unable to parse the date $inDate")
    }

    /**
     * Attempts to parse a date string into a LocalDate or throws BusinessException if parsing fails.
     * @param inDate the date as a string, defaulting to "today"
     * @return LocalDate object representing the parsed date
     * @throws BusinessException if the date cannot be parsed
     */
    fun getDate(inDate: String = TODAY): LocalDate {
        try {
            return getFormattedDate(inDate)
        } catch (_: DateTimeParseException) {
            throw BusinessException("Unable to parse the date $inDate")
        }
    }

    /**
     * Checks if the specified date string represents today's date.
     * @param inDate the date as a string, defaulting to "today"
     * @return true if the date is today, false otherwise
     */
    fun isToday(inDate: String = TODAY): Boolean =
        if (inDate.isBlank() || TODAY == inDate.lowercase(Locale.getDefault())) {
            true // Null date is "today"
        } else {
            getFormattedDate(inDate).isEqual(LocalDate.now(zoneId))
        }

    /**
     * Returns an OffsetDateTime for now or for a specified date.
     * @param date the date as a string
     * @return OffsetDateTime representing now or the specified date at the current time
     */
    fun offsetNow(date: String): OffsetDateTime =
        if (isToday(date)) {
            OffsetDateTime.now(UTC)
        } else {
            OffsetDateTime.of(
                getFormattedDate(date).atTime(LocalTime.now(zoneId)),
                UTC
            )
        }

    /**
     * Years between two dates: actual days over 365, the day count of the GIPS handbook's own IRR
     * formula and of XIRR in Excel and LibreOffice. A leap year counts as 366/365 of a year.
     * Negative when [endDate] precedes [startDate].
     */
    fun calculateYearFraction(
        startDate: LocalDate,
        endDate: LocalDate
    ): Double =
        if (endDate.isBefore(startDate)) {
            -calculateYearFraction(endDate, startDate)
        } else {
            interestAccrual.yearFraction(startDate, endDate, DayCountConvention.ACT_365_FIXED).toDouble()
        }
}