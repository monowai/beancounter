package com.beancounter.position.accumulation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.needsHoldingRate
import org.springframework.stereotype.Component

/**
 * Reads the trade-date rate into a holding's own currency, for a trn in a currency that its stored
 * rates do not take there: a cost in NZD on a USD holding, in a portfolio that knows only NZD.
 */
@Component
class HoldingRates(
    fxService: FxService,
    tokenService: TokenService
) {
    private val market = MarketRates(fxService, tokenService)

    /** Sets [Trn.tradeHoldingRate] on each of [trns] that needs it. One with no rate is left without. */
    fun stamp(trns: Collection<Trn>) =
        trns.filter { it.needsHoldingRate }.groupBy { it.tradeDate }.forEach { (date, onDay) ->
            val rates = market.on(date, onDay.map(::pair).toSet())
            onDay.forEach { it.tradeHoldingRate = rates[pair(it)]?.rate }
        }

    private fun pair(trn: Trn) = IsoCurrencyPair(trn.tradeCurrency.code, Positions.holdingCurrency(trn).code)
}