package com.beancounter.position.proof

import com.beancounter.auth.TokenService
import com.beancounter.client.Assets
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.DateUtils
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
import com.beancounter.position.accumulation.HoldingRates
import com.beancounter.position.accumulation.IncomeBehaviour
import com.beancounter.position.accumulation.ReduceBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.SplitBehaviour
import com.beancounter.position.accumulation.TradeDayRates
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import com.beancounter.position.allocation.AllocationService
import com.beancounter.position.allocation.SectorExposureService
import com.beancounter.position.holdings.PositionService
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.PositionIrr
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.marketvalue.FxUtils
import com.beancounter.position.marketvalue.Gains
import com.beancounter.position.marketvalue.MarketValue
import com.beancounter.position.marketvalue.PositionCalculationSupport
import com.beancounter.position.marketvalue.PositionValuationService
import com.beancounter.position.marketvalue.ValuationDataSource
import com.beancounter.position.networth.HoldingsChange
import com.beancounter.position.networth.NetWorthService
import com.beancounter.position.performance.AggregatePerformanceComposer
import com.beancounter.position.performance.ChartValuer
import com.beancounter.position.performance.PerformanceInputs
import com.beancounter.position.performance.PerformanceService
import com.beancounter.position.performance.SnapshotReplayer
import com.beancounter.position.performance.TwrBoundary
import com.beancounter.position.performance.cache.NoOpPerformanceCacheService
import com.beancounter.position.performance.cache.PerformanceSnapshotCache
import com.beancounter.position.valuation.AggregateValuationRequest
import com.beancounter.position.valuation.EarmarkService
import com.beancounter.position.valuation.MarketValueUpdateProducer
import com.beancounter.position.valuation.PortfolioConsolidation
import com.beancounter.position.valuation.PortfolioPositions
import com.beancounter.position.valuation.ValuationService
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.messaging.Message
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Asks svc-position's own services for what bc-view asks them: each portfolio, all of them together and the
 * net worth, over one history. Only the clients that read bc-data are faked, see [ServedHistory].
 */
class PortfoliosEngine {
    private val served = ServedHistory()
    private val today = ClosingDay()

    /** Each portfolio with the market value its last valuation published, as bc-data stores it. */
    private val stored = mutableMapOf<String, Portfolio>()

    private val tokenService =
        mock<TokenService>(stubOnly = true) {
            on { bearerToken } doReturn "token"
            on { subject } doReturn "owner"
            on { isWidgetToken } doReturn false
        }
    private val streamBridge =
        mock<StreamBridge>(stubOnly = true) {
            on { send(any<String>(), any<Any>()) } doAnswer {
                val portfolio = it.getArgument<Message<Portfolio>>(1).payload
                stored[portfolio.id] = portfolio
                true
            }
        }
    private val accumulator = accumulator()
    private val boundary = TwrBoundary()
    private val irrCalculator = IrrCalculator(dateUtils = today)
    private val valuationService = valuationService()
    private val allocationService = AllocationService(tokenService, served.accounts)
    private val sectorExposureService = SectorExposureService(served.marketData)
    private val netWorthService =
        NetWorthService(
            valuationService,
            served.accounts,
            served.fx,
            tokenService,
            HoldingsChange(served.prices, served.fx, tokenService, today),
            mock<Assets> {
                on { find(any()) } doAnswer
                    { call ->
                        call
                            .getArgument<String>(
                                0
                            ).let { Asset(code = it, id = it, name = it, market = Market("PRIVATE")) }
                    }
            }
        )
    private val performanceService =
        PerformanceService(
            ChartValuer(
                PerformanceInputs(
                    served.trns,
                    served.prices,
                    TradeDayRates(served.fx, tokenService),
                    tokenService,
                    boundary
                ),
                SnapshotReplayer(accumulator, boundary),
                PerformanceSnapshotCache(NoOpPerformanceCacheService())
            ),
            TwrCalculator(),
            AggregatePerformanceComposer(irrCalculator),
            today
        )

    fun value(history: JsonNode): Map<String, Any?> {
        val asAt = history["asAt"].asString()
        val display = history["displayCurrency"].asString()
        val portfolios = history["portfolios"].values().map(::portfolio)
        served.history = history
        today.closing = LocalDate.parse(asAt)
        stored.clear()
        val months = monthsOf(history)
        return mapOf(
            "id" to history["id"].asString(),
            "portfolios" to
                portfolios.associate {
                    it.id to
                        orWhyNot {
                            view(
                                valuationService.getPositions(it, asAt, true).data,
                                performanceService.calculate(it, months).data
                            )
                        }
                },
            "combined" to
                orWhyNot {
                    view(
                        valuationService
                            .getAggregatedPositions(
                                AggregateValuationRequest(portfolios, asAt, value = true, targetCurrencyCode = display)
                            ).data,
                        performanceService.aggregate(portfolios, months, Currency(display)).data
                    )
                },
            "netWorth" to
                orWhyNot { netWorthService.calculate(portfolios.map { stored[it.id] ?: it }, asAt, display) },
            "brokerView" to history["served"]["brokerHoldings"]
        )
    }

    private fun view(
        positions: Positions,
        performance: Any
    ) = mapOf(
        "positions" to positions,
        "allocation" to allocationService.calculateAllocation(positions),
        "sectors" to sectorExposureService.calculateSectorExposure(positions),
        "performance" to performance
    )

    /** A view that fails leaves the others to be compared. */
    @Suppress("TooGenericExceptionCaught")
    private fun orWhyNot(answer: () -> Any): Any =
        try {
            answer()
        } catch (e: Exception) {
            mapOf("error" to "${e.javaClass.simpleName}: ${e.message}")
        }

    private fun portfolio(node: JsonNode) =
        Portfolio(
            node["id"].asString(),
            currency = Currency(node["currency"].asString()),
            base = Currency(node["base"].asString())
        )

    /** Far enough back for the chart to open before the first trade. */
    private fun monthsOf(history: JsonNode): Int {
        val first = LocalDate.parse(history["series"].values().first()["date"].asString())
        return ChronoUnit.MONTHS.between(first, today.date).toInt() + 1
    }

    private fun accumulator(): Accumulator {
        val currencyResolver = CurrencyResolver()
        val cashAccumulator = CashAccumulator(currencyResolver)
        return Accumulator(
            TrnBehaviourFactory(
                listOf(
                    BuyBehaviour(),
                    SellBehaviour(currencyResolver),
                    ReduceBehaviour(currencyResolver),
                    DividendBehaviour(),
                    SplitBehaviour(),
                    CostAdjustBehaviour(),
                    BalanceBehaviour(currencyResolver),
                    DepositBehaviour(cashAccumulator),
                    WithdrawalBehaviour(cashAccumulator),
                    IncomeBehaviour(currencyResolver),
                    ExpenseBehaviour(currencyResolver),
                    DeductionBehaviour(cashAccumulator),
                    FxBuyBehaviour(currencyResolver)
                )
            )
        )
    }

    private fun valuationService(): ValuationService {
        val gains = Gains()
        return ValuationService(
            PositionValuationService(
                marketValue = MarketValue(gains),
                gains = gains,
                dateUtils = today,
                positionIrr = PositionIrr(irrCalculator),
                valuationDataSource =
                    ValuationDataSource(served.prices, served.fx, FxUtils(), served.classifications, tokenService),
                calculationSupport = PositionCalculationSupport()
            ),
            PortfolioPositions(
                served.trns,
                PositionService(accumulator, HoldingRates(served.fx, tokenService)),
                EarmarkService(served.trns),
                tokenService,
                TradeDayRates(served.fx, tokenService)
            ),
            PortfolioConsolidation(served.static),
            MarketValueUpdateProducer(streamBridge, today),
            tokenService,
            cacheTtlSeconds = 0
        )
    }
}

/** Every history closes on its own "today". */
private class ClosingDay : DateUtils() {
    var closing: LocalDate = LocalDate.EPOCH

    override val date: LocalDate get() = closing

    override fun today(): String = closing.toString()

    override fun getFormattedDate(
        inDate: String,
        dateFormats: List<String>
    ): LocalDate = if (inDate.equals(TODAY, ignoreCase = true)) closing else super.getFormattedDate(inDate, dateFormats)

    override fun isToday(inDate: String): Boolean = getFormattedDate(inDate.ifBlank { TODAY }) == closing
}