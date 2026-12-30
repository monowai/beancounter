package com.beancounter.position.irr

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.ClassificationClient
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.accumulation.AccumulationOrder
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BalanceBehaviour
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CostAdjustBehaviour
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DeductionBehaviour
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.DividendBehaviour
import com.beancounter.position.accumulation.ExpenseBehaviour
import com.beancounter.position.accumulation.FxBuyBehaviour
import com.beancounter.position.accumulation.IncomeBehaviour
import com.beancounter.position.accumulation.ReduceBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import com.beancounter.position.accumulation.expecting
import com.beancounter.position.accumulation.withSameDayReversalsRated
import com.beancounter.position.marketvalue.FxUtils
import com.beancounter.position.marketvalue.Gains
import com.beancounter.position.marketvalue.MarketValue
import com.beancounter.position.marketvalue.PositionCalculationSupport
import com.beancounter.position.marketvalue.PositionValuationService
import com.beancounter.position.marketvalue.ValuationDataSource
import com.beancounter.position.performance.EdgeCrossings
import com.beancounter.position.valuation.PortfolioConsolidation
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

internal val VALUED_ON: LocalDate = LocalDate.of(2026, 1, 2)

/**
 * [trns] accumulated and valued on [VALUED_ON] at [closes] of [pricedOn] and [rates], as a request for them
 * is. A price has not moved since the day before.
 */
internal fun valued(
    portfolio: Portfolio,
    trns: List<Trn>,
    closes: Map<Asset, String>,
    rates: Map<Pair<Currency, Currency>, String> = emptyMap(),
    pricedOn: LocalDate = VALUED_ON
): Positions = valuation(closes, rates, pricedOn).value(accumulated(portfolio, trns), listOf(mock()))

/** The holdings that portfolios of [portfolio]'s currencies with each of [perPortfolio] have together. */
internal fun valuedTogether(
    portfolio: Portfolio,
    perPortfolio: List<List<Trn>>,
    closes: Map<Asset, String>
): Positions {
    val each = perPortfolio.map { portfolio to accumulated(portfolio, it) }
    val together = PortfolioConsolidation(mock()).consolidate(portfolio, each)
    return valuation(closes, emptyMap()).value(together.apply { asAt = VALUED_ON.toString() }, listOf(mock()))
}

/** [recorded] as a request for them accumulates them, not yet valued. */
internal fun accumulated(
    portfolio: Portfolio,
    recorded: List<Trn>
): Positions {
    val trns = recorded.withSameDayReversalsRated()
    val positions = Positions(portfolio, asAt = VALUED_ON.toString()).expecting(trns)
    val edge = EdgeCrossings(fullAccumulator())
    AccumulationOrder.of(trns).forEach { edge.record(it, positions) }
    return positions
}

/** An accumulator that knows every type of entry a holding or an account can have. */
internal fun fullAccumulator(): Accumulator {
    val cashAccumulator = CashAccumulator(CurrencyResolver())
    return Accumulator(
        TrnBehaviourFactory(
            listOf(
                BalanceBehaviour(CurrencyResolver()),
                BuyBehaviour(),
                SellBehaviour(),
                ReduceBehaviour(),
                ExpenseBehaviour(),
                DividendBehaviour(),
                IncomeBehaviour(),
                CostAdjustBehaviour(),
                DeductionBehaviour(cashAccumulator),
                DepositBehaviour(cashAccumulator),
                WithdrawalBehaviour(cashAccumulator),
                FxBuyBehaviour(CurrencyResolver())
            )
        )
    )
}

private fun valuation(
    closes: Map<Asset, String>,
    rates: Map<Pair<Currency, Currency>, String>,
    pricedOn: LocalDate = VALUED_ON
): PositionValuationService {
    val prices =
        PriceResponse(
            closes.mapValues { (_, close) -> BigDecimal(close) }.map { (asset, close) ->
                MarketData(asset, priceDate = pricedOn, close = close, previousClose = close)
            }
        )
    val fx =
        FxResponse(
            FxPairResults(
                rates
                    .map { (pair, rate) ->
                        IsoCurrencyPair(pair.first.code, pair.second.code) to
                            FxRate(pair.first, pair.second, BigDecimal(rate), VALUED_ON)
                    }.toMap()
            )
        )
    val dataSource =
        ValuationDataSource(
            mock<PriceService> { on { getPrices(any(), any()) } doReturn prices },
            mock<FxService> { on { getRates(any(), any()) } doReturn fx },
            FxUtils(),
            mock<ClassificationClient> { on { getClassifications(any()) } doReturn BulkClassificationResponse() },
            mock<TokenService> { on { bearerToken } doReturn "token" }
        )
    val gains = Gains()
    return PositionValuationService(
        marketValue = MarketValue(gains),
        gains = gains,
        dateUtils = DateUtils(),
        positionIrr = PositionIrr(IrrCalculator(minHoldingDays = 365, dateUtils = DateUtils())),
        valuationDataSource = dataSource,
        calculationSupport = PositionCalculationSupport()
    )
}