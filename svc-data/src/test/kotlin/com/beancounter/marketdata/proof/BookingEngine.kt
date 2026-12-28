package com.beancounter.marketdata.proof

import com.beancounter.client.FxService
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.AccountingType
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Broker
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.common.utils.NumberUtils
import com.beancounter.common.utils.TradeCalculator
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.broker.BrokerRepository
import com.beancounter.marketdata.broker.BrokerService
import com.beancounter.marketdata.cash.CashAutoSettleService
import com.beancounter.marketdata.cash.TradeCashLegs
import com.beancounter.marketdata.currency.CurrencyService
import com.beancounter.marketdata.portfolio.FundingPortfolios
import com.beancounter.marketdata.portfolio.PortfolioAccessControl
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.portfolio.WritablePortfolios
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.BalanceContributionStamper
import com.beancounter.marketdata.trn.CashTrnServices
import com.beancounter.marketdata.trn.TrnChangeEffects
import com.beancounter.marketdata.trn.TrnFinder
import com.beancounter.marketdata.trn.TrnInputMapper
import com.beancounter.marketdata.trn.TrnMigrator
import com.beancounter.marketdata.trn.TrnPostProcessor
import com.beancounter.marketdata.trn.TrnService
import com.beancounter.marketdata.trn.broker.TrnBrokerService
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.util.Optional

/**
 * Books a history of several portfolios through bc-data's own write path and reads it back
 * through its own queries, so the funding portfolio's cash legs, the rates a trade does not carry and
 * each broker's units are bc-data's work and not the adapter's.
 *
 * Faked, because the history states them: who is asking, the master data and the day's FX rates.
 * A contribution is the history's own too: bc-data estimates one from a monthly amount.
 */
class BookingEngine {
    private val database = BookingDatabase()
    private lateinit var books: Books

    private val currencyService =
        mock<CurrencyService>(stubOnly = true) { on { getCode(any()) } doAnswer { Currency(it.getArgument(0)) } }
    private val assetFinder =
        mock<AssetFinder>(stubOnly = true) {
            on { find(any()) } doAnswer { books.assets.getValue(it.getArgument(0)) }
            on { findOrNull(any()) } doAnswer { books.assets[it.getArgument<String>(0)] }
        }
    private val assetService =
        mock<AssetService>(stubOnly = true) {
            on { findOrCreate(any()) } doAnswer {
                val input = it.getArgument<AssetInput>(0)
                books.assets.getValue("${input.market}:${input.code}")
            }
        }
    private val brokerRepository =
        mock<BrokerRepository>(stubOnly = true) {
            on { findById(any()) } doAnswer { Optional.ofNullable(books.brokers[it.getArgument<String>(0)]) }
        }
    private val brokerService =
        mock<BrokerService>(stubOnly = true) {
            on { findById(any(), any()) } doAnswer { Optional.ofNullable(books.brokers[it.getArgument<String>(0)]) }
        }
    private val portfolioService =
        mock<PortfolioService>(stubOnly = true) {
            on { findOrNull(any()) } doAnswer { books.portfolios[it.getArgument<String>(0)] }
            on { find(any()) } doAnswer { books.portfolios.getValue(it.getArgument(0)) }
        }
    private val systemUserService =
        mock<SystemUserService>(stubOnly = true) { on { getOrThrow() } doAnswer { books.owner } }
    private val fxService =
        mock<FxService>(stubOnly = true) {
            on { getRates(any(), anyOrNull()) } doAnswer { books.rates(it.getArgument(0)) }
        }
    private val mapper =
        TrnInputMapper(
            assetFinder,
            currencyService,
            TradeCalculator(NumberUtils()),
            CashTrnServices(assetFinder, assetService, currencyService, mock(stubOnly = true)),
            FxTransactions(fxService),
            KeyGenUtils(),
            brokerRepository
        )
    private val accessControl = PortfolioAccessControl(systemUserService, mock(stubOnly = true))
    private val portfolioRepository =
        mock<PortfolioRepository>(stubOnly = true) {
            on { findById(any()) } doAnswer { Optional.ofNullable(books.portfolios[it.getArgument<String>(0)]) }
        }
    private val fundingPortfolios = FundingPortfolios(portfolioRepository, accessControl)
    private val tradeCashLegs = TradeCashLegs(database.trns, fundingPortfolios)
    private val postProcessor =
        TrnPostProcessor(
            TrnMigrator(),
            database.trns,
            BalanceContributionStamper(mock(stubOnly = true)),
            systemUserService,
            accessControl
        )
    private val finder = TrnFinder(database.trns, portfolioService, DateUtils(), postProcessor)
    private val trnService =
        TrnService(
            database.trns,
            mapper,
            WritablePortfolios(portfolioService, accessControl),
            TrnChangeEffects(
                CashAutoSettleService(
                    fundingPortfolios,
                    mapper,
                    database.trns,
                    KeyGenUtils(),
                    tradeCashLegs
                ),
                tradeCashLegs,
                mock(stubOnly = true),
                accessControl
            ),
            finder
        )
    private val brokerTrns = TrnBrokerService(database.trns, brokerService, systemUserService, TrnMigrator())

    /** What bc-data serves for [history]: each portfolio's trns and proposed cash legs, and each broker's units. */
    fun book(history: JsonNode): Map<String, Any?> =
        database.forgetting {
            books = Books(history)
            books.masterData().forEach(database::keep)
            history["trns"].values().forEach { trn ->
                val portfolio = books.portfolios.getValue(trn["portfolio"].asString())
                val booked = trnService.save(portfolio, TrnRequest(portfolio.id, listOf(input(history, trn))))
                trn.decimal("contribution")?.let { booked.single().contribution = it }
            }
            val asAt = LocalDate.parse(history["asAt"].asString())
            mapOf(
                "trns" to
                    books.portfolios.mapValues { (_, portfolio) ->
                        TrnResponse(finder.findForPortfolio(portfolio, asAt))
                    },
                "proposedCash" to
                    books.portfolios.mapValues { (id, _) -> TrnResponse(finder.findProposedCash(id, asAt)) },
                "brokerHoldings" to
                    books.brokers.mapValues { (id, _) ->
                        brokerTrns
                            .getBrokerHoldings(
                                id
                            ).holdings
                            .associate { it.assetId to it.quantity.toPlainString() }
                    }
            )
        }

    private fun input(
        history: JsonNode,
        trn: JsonNode
    ): TrnInput {
        val amount = trn.decimal("tradeAmount") ?: BigDecimal.ZERO
        val cashAmount = trn.decimal("cashAmount") ?: BigDecimal.ZERO
        val id = trn["id"].asString()
        return TrnInput(
            callerRef = CallerRef("PROOF", history["id"].asString(), id),
            assetId = trn["asset"].asString(),
            cashAssetId = trn.text("cashAccount"),
            trnType = TrnType.valueOf(trn["type"].asString()),
            quantity = trn.decimal("quantity") ?: BigDecimal.ZERO,
            tradeCurrency = trn["tradeCurrency"].asString(),
            cashCurrency = trn.text("cashCurrency"),
            tradeBaseRate = trn.decimal("rateToBase") ?: BigDecimal.ZERO,
            tradePortfolioRate = trn.decimal("rateToPortfolio") ?: BigDecimal.ZERO,
            tradeCashRate =
                if (cashAmount.signum() == 0 || amount.signum() == 0) {
                    BigDecimal.ONE
                } else {
                    cashAmount.abs().divide(amount.abs(), MathContext.DECIMAL64)
                },
            tradeDate = LocalDate.parse(trn["date"].asString()),
            settleDate = trn.text("settleDate")?.let(LocalDate::parse),
            tradeAmount = amount,
            status = trn.text("status")?.let(TrnStatus::valueOf) ?: TrnStatus.SETTLED,
            cashAmount = cashAmount,
            brokerId = trn.text("broker")
        )
    }
}

private const val CASH = "CASH"

/** bc-data's category for each class of holding the history names. */
private val CATEGORIES =
    mapOf(
        "Cash" to AssetCategory.ACCOUNT,
        "Equity" to "EQUITY",
        "ETF" to "ETF",
        "Mutual Fund" to AssetCategory.MUTUAL_FUND,
        "Property" to AssetCategory.RE,
        "Retirement Fund" to AssetCategory.POLICY
    )

private fun JsonNode.text(field: String): String? = this[field]?.takeUnless { it.isNull }?.asString()

private fun JsonNode.decimal(field: String): BigDecimal? = text(field)?.let(::BigDecimal)

/** One history's owner, portfolios, brokers and assets as bc-data stores them, and its FX rates. */
private class Books(
    private val history: JsonNode
) {
    val owner = SystemUser("owner", cashPortfolioId = history.text("ownerCashPortfolio"))

    val portfolios: Map<String, Portfolio> =
        history["portfolios"].values().associate {
            val id = it["id"].asString()
            id to
                Portfolio(
                    id,
                    currency = Currency(it["currency"].asString()),
                    base = Currency(it["base"].asString()),
                    owner = owner,
                    cashPortfolioId = it.text("cashPortfolio")
                )
        }

    val brokers: Map<String, Broker> =
        history["trns"].values().mapNotNull { it.text("broker") }.distinct().sorted().associateWith {
            Broker(it, it, owner)
        }

    private val accountingTypes = mutableMapOf<String, AccountingType>()

    val assets: Map<String, Asset> =
        history["assets"].properties().associate { (code, asset) ->
            code to
                asset(
                    code,
                    code,
                    asset["market"].asString(),
                    CATEGORIES.getValue(asset["class"].asString()),
                    asset["currency"].asString()
                )
        } + cashCurrencies().associate { "$CASH:$it" to asset("$CASH:$it", it, CASH, AssetCategory.CASH, it) }

    /** Everything a trn points at, in the order it can be stored. */
    fun masterData(): List<Any> =
        listOf(owner) + portfolios.values + brokers.values + accountingTypes.values + assets.values

    /** The rates of the requested date, or the last ones for a day still to come. A pair without a rate is left out. */
    fun rates(request: FxRequest): FxResponse {
        val day = history["series"].values().lastOrNull { it["date"].asString() <= request.rateDate }
        val known =
            request.pairs.mapNotNull { pair ->
                day?.get("rates")?.get(pair.from)?.decimal(pair.to)?.let {
                    pair to FxRate(Currency(pair.from), Currency(pair.to), it)
                }
            }
        return FxResponse(FxPairResults(known.toMap<IsoCurrencyPair, FxRate>()))
    }

    private fun cashCurrencies(): Set<String> =
        history["trns"]
            .values()
            .flatMap { trn ->
                listOfNotNull(
                    trn.text("cashCurrency"),
                    trn["asset"]
                        .asString()
                        .takeIf {
                            it.startsWith("$CASH:")
                        }?.removePrefix("$CASH:")
                )
            }.toSet()

    private fun asset(
        id: String,
        code: String,
        market: String,
        category: String,
        currency: String
    ) = Asset(
        code,
        id = id,
        market = BookingDatabase.market(market, currency),
        category = category,
        // The owner has asked for this account to be part of the performance chart.
        includeInPerformance = market == "PRIVATE",
        accountingType =
            accountingTypes.getOrPut("$category $currency") {
                AccountingType("$category $currency", category, Currency(currency))
            }
    )
}