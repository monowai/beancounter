package com.beancounter.position.accumulation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import org.slf4j.LoggerFactory
import org.springframework.web.client.RestClientException
import java.math.BigDecimal
import java.time.LocalDate

private typealias DayPair = Pair<LocalDate, IsoCurrencyPair>

/** Reads the market's rates on past dates. A rate that cannot be read is left out: it is not known. */
internal class MarketRates(
    private val fxService: FxService,
    private val tokenService: TokenService
) {
    private val log = LoggerFactory.getLogger(MarketRates::class.java)

    /**
     * The rate of each of [needed], stored ones in one read. A day that has none stored, or none from
     * around it, is read on its own, which has bc-data fetch and keep it.
     */
    fun of(needed: Set<DayPair>): Map<DayPair, BigDecimal> {
        if (needed.isEmpty()) return emptyMap()
        val stored = stored(needed)
        val fetched =
            (needed - stored.keys)
                .groupBy({ it.first }, { it.second })
                .flatMap { (date, pairs) ->
                    on(date, pairs.toSet()).map { (pair, rate) -> (date to pair) to rate.rate }
                }
        return stored + fetched
    }

    private fun stored(needed: Set<DayPair>): Map<DayPair, BigDecimal> {
        val dates = needed.map { it.first }.distinct().sorted()
        val request =
            BulkFxRequest(
                startDate = dates.first().toString(),
                endDate = dates.last().toString(),
                pairs = needed.map { it.second }.toSet(),
                dates = dates.map { it.toString() }
            )
        val found = fxService.getBulkRates(request, tokenService.bearerToken).data
        return needed
            .mapNotNull { day ->
                found[day.first.toString()]
                    ?.rates
                    ?.get(day.second)
                    ?.takeIf { it.date >= day.first.minusDays(CLOSED_DAYS) }
                    ?.let { day to it.rate }
            }.toMap()
    }

    fun on(
        date: LocalDate,
        pairs: Set<IsoCurrencyPair>
    ): Map<IsoCurrencyPair, FxRate> =
        try {
            fxService.getRates(FxRequest(date.toString(), pairs.toMutableSet()), tokenService.bearerToken).data.rates
        } catch (e: RestClientException) {
            unknown(date, pairs, e)
        } catch (e: BusinessException) {
            unknown(date, pairs, e)
        }

    private fun unknown(
        date: LocalDate,
        pairs: Set<IsoCurrencyPair>,
        cause: Exception
    ): Map<IsoCurrencyPair, FxRate> {
        log.warn("No rates for {} on {}: the amounts that need them are unknown", pairs, date, cause)
        return emptyMap()
    }

    private companion object {
        /** The longest that markets stay closed: an older rate is not the day's. */
        const val CLOSED_DAYS = 10L
    }
}