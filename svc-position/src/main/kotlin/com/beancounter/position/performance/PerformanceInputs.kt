package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.EnsureHistoryRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.IsoCurrencyPair.Companion.toPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.accumulation.AccumulationOrder
import com.beancounter.position.accumulation.TradeDayRates
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.concurrent.Executor

/**
 * What a performance pass reads from bc-data: a portfolio's trns, then every price
 * and FX rate its valuation dates need in two bulk calls, so no date costs a
 * round-trip of its own.
 */
@Component
class PerformanceInputs(
    private val trnService: TrnService,
    private val priceService: PriceService,
    private val fxRateService: FxService,
    private val tokenService: TokenService,
    private val boundary: TwrBoundary,
    @Qualifier("performanceNudgeExecutor")
    private val nudgeExecutor: Executor = Executor(Runnable::run)
) {
    private val cashUtils = CashUtils()
    private val tradeDayRates = TradeDayRates(fxRateService, tokenService)

    /** [portfolio]'s settled trns to date, oldest first, in the currency it is asked for in. */
    fun transactions(portfolio: Portfolio): List<Trn> {
        val trns =
            trnService
                .query(portfolio, DateUtils.TODAY)
                .data
                .toTrns()
                .filter { it.status == TrnStatus.SETTLED }
        return tradeDayRates.restate(AccumulationOrder.counted(trns), portfolio)
    }

    /**
     * Prices and FX rates for every date in [valuationDates], which always open and
     * close the requested window, and for the earlier days units, or money in another currency, moved in or out on. The assets
     * valued are added to [historyAssetIds], for the caller to send one nudge for all its portfolios; see
     * [ensureAssetHistory].
     */
    fun prices(
        portfolio: Portfolio,
        transactions: List<Trn>,
        valuationDates: List<LocalDate>,
        historyAssetIds: MutableSet<String>
    ): HistoricalPrices {
        val token = tokenService.bearerToken
        val assets = collectAssets(transactions)
        val opened = valuationDates.first()
        val dates = (transferDates(transactions).filter { it < opened } + valuationDates).distinct()
        val rateDates = (dates + foreignFlowDates(transactions, portfolio).filter { it < opened }).distinct().sorted()
        historyAssetIds.addAll(
            assets.mapNotNull { it.resolvedAsset?.id ?: it.assetId.takeIf { id -> id.isNotEmpty() } }
        )
        return HistoricalPrices(
            prefetchPrices(assets, collectSplits(transactions), dates, token),
            prefetchFxRates(collectFxPairs(transactions, portfolio), rateDates, token),
            boundary
        )
    }

    /**
     * Asks svc-data to backfill price history for [assetIds] from [startDate], without waiting: long charts
     * become complete over several requests, and none waits for years of prices from a provider.
     */
    fun ensureAssetHistory(
        assetIds: Collection<String>,
        startDate: LocalDate
    ) {
        if (assetIds.isEmpty()) return
        ensureAssetHistory(assetIds, startDate, tokenService.bearerToken)
    }

    private fun ensureAssetHistory(
        assetIds: Collection<String>,
        startDate: LocalDate,
        token: String
    ) {
        if (assetIds.isEmpty()) return
        // Truly fire-and-forget: dispatch the HTTP call onto a dedicated executor so
        // the request thread doesn't wait on the round-trip to svc-data. svc-data
        // returns immediately (it only schedules the backfill), but even the bare
        // RPC adds latency we don't want on every calculate().
        nudgeExecutor.execute {
            try {
                priceService.ensureHistory(
                    EnsureHistoryRequest(assetIds = assetIds.distinct(), fromDate = startDate),
                    token
                )
            } catch (
                @Suppress("TooGenericExceptionCaught")
                e: Exception
            ) {
                // Non-fatal — performance calc continues with whatever is in the DB.
                log.warn("ensureHistory call failed (continuing)", e)
            }
        }
    }

    private fun collectAssets(transactions: List<Trn>): List<PriceAsset> =
        transactions
            .map { it.asset }
            .filter { !cashUtils.isCash(it) && !boundary.isExcluded(it) }
            .distinctBy { it.id }
            .map { PriceAsset(it) }

    /** Units moved in or out are worth that day's price, whether or not it is one to show. */
    private fun transferDates(transactions: List<Trn>): List<LocalDate> =
        transactions.filter { boundary.isInKindTransfer(it) }.map { it.tradeDate }

    /** Money that moved is worth what it was that day in the chart's currency. */
    private fun foreignFlowDates(
        transactions: List<Trn>,
        portfolio: Portfolio
    ): List<LocalDate> =
        transactions
            .filter { boundary.isFlowEvent(it) }
            .filter { trn ->
                listOfNotNull(trn.tradeCurrency, trn.cashCurrency).any { it.code != portfolio.currency.code }
            }.map { it.tradeDate }

    private fun collectFxPairs(
        transactions: List<Trn>,
        portfolio: Portfolio
    ): Set<IsoCurrencyPair> =
        transactions
            .flatMap { trn -> listOfNotNull(trn.tradeCurrency, trn.cashCurrency, trn.asset.market.currency) }
            .mapNotNull { currency -> toPair(currency, portfolio.currency) }
            .toSet()

    /** The portfolio's own splits: price history does not always record them. */
    private fun collectSplits(transactions: List<Trn>): Map<String, List<SplitEvent>> =
        transactions
            .filter { it.trnType == TrnType.SPLIT }
            .groupBy({ it.asset.id }, { SplitEvent(it.tradeDate, it.quantity) })

    private fun prefetchPrices(
        assets: List<PriceAsset>,
        splits: Map<String, List<SplitEvent>>,
        dates: List<LocalDate>,
        token: String
    ): BulkPriceResponse {
        if (assets.isEmpty()) return BulkPriceResponse()
        val request = BulkPriceRequest(dates.map { it.toString() }, assets, splits, closesOnly = true)
        return priceService.getBulkPrices(request, token)
    }

    private fun prefetchFxRates(
        pairs: Set<IsoCurrencyPair>,
        valuationDates: List<LocalDate>,
        token: String
    ): Map<String, FxPairResults> {
        if (pairs.isEmpty()) return emptyMap()
        val request =
            BulkFxRequest(
                startDate = valuationDates.first().toString(),
                endDate = valuationDates.last().toString(),
                pairs = pairs,
                // Send the exact valuation dates so svc-data narrows its DB load to
                // those + a small lookback. Sending only [startDate, endDate] would
                // eager-load every cached FxRate in range (10y for the "ALL" wealth
                // chart) and OOM bc-data — DATA-45, 2026-05-18.
                dates = valuationDates.map { it.toString() }
            )
        return fxRateService.getBulkRates(request, token).data
    }

    companion object {
        private val log = LoggerFactory.getLogger(PerformanceInputs::class.java)
    }
}