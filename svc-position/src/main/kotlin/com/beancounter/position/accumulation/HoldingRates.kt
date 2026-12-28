package com.beancounter.position.accumulation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.needsHoldingRate
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClientException
import java.time.LocalDate

/**
 * Reads the trade-date rate into a holding's own currency, for a trn in a currency that its stored
 * rates do not take there: a cost in NZD on a USD holding, in a portfolio that knows only NZD.
 */
@Component
class HoldingRates(
    private val fxService: FxService,
    private val tokenService: TokenService
) {
    private val log = LoggerFactory.getLogger(HoldingRates::class.java)

    /** Sets [Trn.tradeHoldingRate] on each of [trns] that needs it. One with no rate is left without. */
    fun stamp(trns: Collection<Trn>) =
        trns.filter { it.needsHoldingRate }.groupBy { it.tradeDate }.forEach { (date, onDay) ->
            val rates = ratesOn(date, onDay.map(::pair).toMutableSet())
            onDay.forEach { it.tradeHoldingRate = rates[pair(it)]?.rate }
        }

    private fun pair(trn: Trn) = IsoCurrencyPair(trn.tradeCurrency.code, Positions.holdingCurrency(trn).code)

    private fun ratesOn(
        date: LocalDate,
        pairs: MutableSet<IsoCurrencyPair>
    ): Map<IsoCurrencyPair, FxRate> =
        try {
            fxService.getRates(FxRequest(date.toString(), pairs), tokenService.bearerToken).data.rates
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
        log.warn("No rates for {} on {}: the gains that need them are unknown", pairs, date, cause)
        return emptyMap()
    }
}
