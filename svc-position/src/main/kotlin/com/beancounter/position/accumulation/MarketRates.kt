package com.beancounter.position.accumulation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import org.slf4j.LoggerFactory
import org.springframework.web.client.RestClientException
import java.math.BigDecimal
import java.time.LocalDate

/** Reads the market's rates on past dates. A rate that cannot be read is left out: it is not known. */
internal class MarketRates(
    private val fxService: FxService,
    private val tokenService: TokenService
) {
    private val log = LoggerFactory.getLogger(MarketRates::class.java)

    /**
     * The rate of each of [needed], stored ones in one read. A day that has none is read on its own,
     * which has bc-data fetch and keep it. bc-data says which rate is still that of a day, for either read.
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
        val found = onDays(needed.map { it.second }.toSet(), needed.map { it.first }.distinct().sorted())
        return needed
            .mapNotNull { day ->
                found[day.first.toString()]
                    ?.rates
                    ?.get(day.second)
                    ?.let { day to it.rate }
            }.toMap()
    }

    /**
     * The stored rates of [pairs] on each of [dates], which are in order; by ISO date. The dates go along, as
     * bc-data would load every rate between the first and the last without them, and ran out of memory on ten years.
     */
    fun onDays(
        pairs: Set<IsoCurrencyPair>,
        dates: List<LocalDate>
    ): Map<String, FxPairResults> {
        val request =
            BulkFxRequest(
                startDate = dates.first().toString(),
                endDate = dates.last().toString(),
                pairs = pairs,
                dates = dates.map { it.toString() }
            )
        return fxService.getBulkRates(request, tokenService.bearerToken).data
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
}