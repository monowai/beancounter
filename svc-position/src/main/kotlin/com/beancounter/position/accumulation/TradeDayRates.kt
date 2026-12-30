package com.beancounter.position.accumulation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.model.Currency
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.rateIntoCurrency
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Restates trns into the currencies of a view other than their own portfolio's, each at the rate of the
 * day it traded, so that what several portfolios paid can be added up in one currency.
 */
@Component
class TradeDayRates(
    fxService: FxService,
    tokenService: TokenService,
    private val pastRates: PastRates? = null
) {
    private val market = MarketRates(fxService, tokenService)

    /**
     * [trns] as if they were kept in [view]'s currency and base. An amount whose day has no rate is not
     * known in the view.
     */
    fun restate(
        trns: List<Trn>,
        view: Portfolio
    ): List<Trn> = restateEach(listOf(view to trns)).single().second

    /** [restate] for the trns of several views, whose rates are all read at once. */
    fun restateEach(trnsOfViews: List<Pair<Portfolio, List<Trn>>>): List<Pair<Portfolio, List<Trn>>> {
        val needed =
            trnsOfViews
                .filterNot { (view, trns) -> trns.areKeptAs(view) }
                .flatMap { (view, trns) -> needed(trns, view) }
                .toSet()
        val rates = pastRates?.of(needed, market::of) ?: market.of(needed)
        return trnsOfViews.map { (view, trns) ->
            view to if (trns.areKeptAs(view)) trns else trns.map { it.restated(view, rates) }
        }
    }

    /** The market's rates of [pairs] on each of [dates], which are in order; by ISO date. */
    fun onDays(
        pairs: Set<IsoCurrencyPair>,
        dates: List<LocalDate>
    ): Map<String, FxPairResults> = if (pairs.isEmpty()) emptyMap() else market.onDays(pairs, dates)

    private fun List<Trn>.areKeptAs(view: Portfolio) =
        all { it.portfolio.currency.code == view.currency.code && it.portfolio.base.code == view.base.code }

    private fun Trn.restated(
        view: Portfolio,
        rates: Map<Pair<LocalDate, IsoCurrencyPair>, BigDecimal>
    ) = copy(
        portfolio = view,
        tradePortfolioRate = rateOf(this, view.currency, rates),
        tradeBaseRate = rateOf(this, view.base, rates),
        tradeHoldingRate = rateIntoCurrency(Positions.holdingCurrency(this).code)
    )

    /** The rate the trn holds when its own portfolio is kept in [into] already, else the market's. */
    private fun rateOf(
        trn: Trn,
        into: Currency,
        rates: Map<Pair<LocalDate, IsoCurrencyPair>, BigDecimal>
    ): BigDecimal =
        when {
            trn.isKeptIn(into) -> trn.rateIntoCurrency(into.code)
            else -> rates[trn.tradeDate to pair(trn, into)]
        } ?: NO_RATE

    private fun Trn.isKeptIn(currency: Currency) =
        currency.code in setOf(tradeCurrency.code, portfolio.currency.code, portfolio.base.code)

    private fun pair(
        trn: Trn,
        into: Currency
    ) = IsoCurrencyPair(trn.tradeCurrency.code, into.code)

    private fun needed(
        trns: List<Trn>,
        view: Portfolio
    ) = trns.flatMap { trn ->
        listOf(view.currency, view.base)
            .filterNot { trn.isKeptIn(it) }
            .map { trn.tradeDate to pair(trn, it) }
    }

    private companion object {
        /** How a trn says that it holds no rate. */
        val NO_RATE: BigDecimal = BigDecimal.ZERO
    }
}