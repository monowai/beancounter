package com.beancounter.position.proof

import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PositionRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.MathUtils.Companion.toMoney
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
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import com.beancounter.position.holdings.PositionService
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.PositionIrr
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.irr.ValuationSnapshot
import com.beancounter.position.irr.calculateSeries
import com.beancounter.position.marketvalue.Gains
import com.beancounter.position.marketvalue.MarketValue
import com.beancounter.position.marketvalue.PositionCalculationSupport
import com.beancounter.position.marketvalue.PositionValuationService
import com.beancounter.position.marketvalue.ValuationData
import com.beancounter.position.marketvalue.ValuationDataSource
import com.beancounter.position.performance.HistoricalPrices
import com.beancounter.position.performance.SnapshotReplayer
import com.beancounter.position.performance.TwrBoundary
import org.mockito.kotlin.mock
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Runs svc-position's production calculation code over one history in the format both proof
 * engines share, without Spring or HTTP. Prices and rates come from the history itself.
 */
class FirstEngine {
    private val dateUtils = DateUtils()
    private val currencyResolver = CurrencyResolver()
    private val cashAccumulator = CashAccumulator(currencyResolver)
    private val accumulator =
        Accumulator(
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
                    DeductionBehaviour(cashAccumulator),
                    IncomeBehaviour(),
                    ExpenseBehaviour(),
                    FxBuyBehaviour(currencyResolver)
                )
            )
        )
    private val positionService = PositionService(accumulator, HoldingRates(mock(), mock()))
    private val boundary = TwrBoundary()
    private val replayer = SnapshotReplayer(accumulator, boundary)
    private val twrCalculator = TwrCalculator()
    private val source = HistorySource()
    private val gains = Gains()
    private val valuationService =
        PositionValuationService(
            marketValue = MarketValue(gains),
            gains = gains,
            dateUtils = dateUtils,
            positionIrr = PositionIrr(IrrCalculator(dateUtils = dateUtils)),
            valuationDataSource = source,
            calculationSupport = PositionCalculationSupport()
        )

    fun value(history: JsonNode): Map<String, Any?> {
        val terms = Terms(history)
        val positions = positionService.build(terms.portfolio, PositionRequest(terms.portfolio.id, terms.trns)).data
        positions.asAt = history["asAt"].asString()
        source.terms = terms
        valuationService.value(
            positions,
            positions.positions.values.map { AssetInput(it.asset.market.code, it.asset.code) }
        )
        val (cash, held) = positions.positions.values.partition { it.asset.market.code == CASH }
        return mapOf(
            "id" to terms.portfolio.id,
            "positions" to held.associate { it.asset.code to report(it) },
            "cash" to cash.associate { it.asset.code to it.quantityValues.getTotal().money() },
            "totals" to totals(positions),
            "growth" to growth(terms)
        )
    }

    private fun report(position: Position) =
        mapOf(
            "quantity" to
                position.quantityValues
                    .getTotal()
                    .stripTrailingZeros()
                    .toPlainString(),
            "in" to position.moneyValues.entries.associate { (bucket, values) -> bucket.name to report(values) }
        )

    private fun report(values: MoneyValues) =
        mapOf(
            "currency" to values.currency.code,
            "costBasis" to values.costBasis?.money(),
            "costValue" to values.costValue?.money(),
            "averageCost" to values.averageCost?.toPlainString(),
            "marketValue" to values.marketValue?.money(),
            "purchases" to values.purchases?.money(),
            "sales" to values.sales?.money(),
            "dividends" to values.dividends?.money(),
            "realisedGain" to values.realisedGain?.money(),
            "unrealisedGain" to values.unrealisedGain?.money(),
            "totalGain" to values.totalGain?.money(),
            "roi" to values.roi?.toDouble(),
            "irr" to values.irr?.toDouble(),
            "lifetimeIrr" to values.lifetimeIrr?.toDouble()
        )

    private fun totals(positions: Positions) =
        positions.totals.filterKeys { it != Position.In.TRADE }.entries.associate { (bucket, totals) ->
            bucket.name to
                mapOf(
                    "marketValue" to totals.marketValue?.money(),
                    "purchases" to totals.purchases?.money(),
                    "sales" to totals.sales?.money(),
                    "dividends" to totals.income?.money(),
                    "totalGain" to totals.gain?.money(),
                    "irr" to totals.irr?.toDouble()
                )
        }

    /** Valued on every date production values a portfolio on, and reported on those the history asks for. */
    private fun growth(terms: Terms): List<Map<String, Any?>> {
        val asked = terms.chartDates
        if (asked.isEmpty()) return emptyList()
        val dates = (replayer.valuationDates(terms.trns, asked.first(), asked.last()) + asked).distinct().sorted()
        val snapshots =
            replayer.replay(
                terms.portfolio,
                terms.trns,
                dates,
                HistoricalPrices(BulkPriceResponse(terms.pricesOn(dates)), terms.ratesByDate, boundary)
            )
        val series =
            twrCalculator.calculateSeries(
                snapshots.map { it.toValuation() }
            )
        return snapshots
            .zip(series)
            .filter { (snapshot, _) ->
                snapshot.valuationDate in asked
            }.map { (snapshot, growth) ->
                mapOf(
                    "date" to snapshot.valuationDate.toString(),
                    "growthOf1000" to growth?.money(),
                    "marketValue" to snapshot.marketValue?.money(),
                    "externalFlow" to snapshot.externalCashFlow?.money()
                )
            }
    }
}

private const val CASH = "CASH"

private fun BigDecimal.money(): String = toMoney(this).toPlainString()

private fun JsonNode.decimal(field: String): BigDecimal? =
    this[field]
        ?.takeUnless {
            it.isNull
        }?.let { BigDecimal(it.asString()) }

private fun JsonNode.decimals(field: String): Map<String, BigDecimal> =
    this[field]?.properties()?.associate { (key, value) -> key to BigDecimal(value.asString()) }.orEmpty()

/** One history in the production model's terms. */
private class Terms(
    history: JsonNode
) {
    val portfolio =
        Portfolio(
            id = history["id"].asString(),
            currency = Currency(history["portfolioCurrency"].asString()),
            base = Currency(history["baseCurrency"].asString())
        )

    private val assets = mutableMapOf<String, Asset>()

    init {
        history["assets"].properties().forEach { (code, asset) ->
            val currency = Currency(asset["currency"].asString())
            assets[code] = Asset(code, market = Market("M-${currency.code}", currencyId = currency.code))
        }
    }

    val trns: List<Trn> = history["trns"].values().map { trn(it) }

    val chartDates: List<LocalDate> = history["series"].orEmpty().map { LocalDate.parse(it["date"].asString()) }

    private val chartPrices: Map<LocalDate, Map<String, BigDecimal>> =
        history["series"].orEmpty().associate { LocalDate.parse(it["date"].asString()) to it.decimals("prices") }

    /** Prices for each of [dates]. A date the history gives none for has the last ones before it, as bc-data does. */
    fun pricesOn(dates: List<LocalDate>): Map<String, Collection<MarketData>> =
        dates.associate { date ->
            val priced = chartDates.last { it <= date }
            date.toString() to
                chartPrices.getValue(priced).map { (code, close) -> marketData(asset(code), date, close) }
        }

    val ratesByDate: Map<String, FxPairResults> =
        history["series"].orEmpty().associate { day ->
            day["date"].asString() to
                FxPairResults(
                    day.decimals("ratesToPortfolio").entries.associate { (code, rate) ->
                        IsoCurrencyPair(code, portfolio.currency.code) to
                            FxRate(Currency(code), portfolio.currency, rate)
                    }
                )
        }

    val prices: Map<String, BigDecimal> = history.decimals("prices")

    val rates: Map<IsoCurrencyPair, FxRate> =
        history["rates"]
            .properties()
            .flatMap { (code, to) ->
                listOf("portfolio" to portfolio.currency, "base" to portfolio.base).map { (field, currency) ->
                    IsoCurrencyPair(code, currency.code) to
                        FxRate(Currency(code), currency, BigDecimal(to[field].asString()))
                }
            }.toMap()

    fun marketData(
        asset: Asset,
        date: LocalDate,
        close: BigDecimal
    ) = MarketData(asset, date, close)

    private fun JsonNode?.orEmpty(): Collection<JsonNode> = this?.values().orEmpty()

    private fun asset(code: String): Asset =
        assets.getOrPut(code) {
            val currency = code.removePrefix("$CASH:")
            Asset(
                currency,
                id = code,
                market = Market(CASH, currencyId = currency),
                category = AssetCategory.CASH
            )
        }

    private fun trn(node: JsonNode): Trn {
        val type = TrnType.valueOf(node["type"].asString())
        val asset = asset(node["asset"].asString())
        val cashCurrency = node["cashCurrency"]?.asString()
        val amount = node.decimal("tradeAmount") ?: BigDecimal.ZERO
        return Trn(
            id = node["id"].asString(),
            trnType = type,
            tradeDate = LocalDate.parse(node["date"].asString()),
            asset = asset,
            quantity = if (TrnType.isCash(type)) amount else node.decimal("quantity") ?: BigDecimal.ZERO,
            tradeAmount = amount,
            tradeCurrency = Currency(node["tradeCurrency"].asString()),
            cashAsset = cashCurrency?.let { asset("$CASH:$it") },
            cashAmount = node.decimal("cashAmount") ?: BigDecimal.ZERO,
            tradeBaseRate = node.decimal("rateToBase") ?: BigDecimal.ONE,
            tradePortfolioRate = node.decimal("rateToPortfolio") ?: BigDecimal.ONE,
            portfolio = portfolio
        )
    }
}

/** The valuation's market data, read from the history instead of bc-data. */
private class HistorySource : ValuationDataSource(mock(), mock(), mock(), mock(), mock()) {
    lateinit var terms: Terms

    override suspend fun read(
        positions: Positions,
        token: String,
        live: Boolean
    ): ValuationData =
        ValuationData(
            PriceResponse(
                positions.positions.values
                    .filter { it.quantityValues.hasPosition() }
                    .map { terms.marketData(it.asset, LocalDate.parse(positions.asAt), priceOf(it)) }
            ),
            FxResponse(FxPairResults(terms.rates)),
            BulkClassificationResponse()
        )

    private fun priceOf(position: Position): BigDecimal =
        if (position.asset.market.code == CASH) BigDecimal.ONE else checkNotNull(terms.prices[position.asset.code])
}