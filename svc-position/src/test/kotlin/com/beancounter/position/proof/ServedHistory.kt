package com.beancounter.position.proof

import com.beancounter.client.FxService
import com.beancounter.client.services.ClassificationClient
import com.beancounter.client.services.MarketDataClient
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.StaticService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.AssetClassificationSummary
import com.beancounter.common.contracts.BulkClassificationResponse
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.EnsureHistoryResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetClassification
import com.beancounter.common.model.AssetExposure
import com.beancounter.common.model.ClassificationItem
import com.beancounter.common.model.ClassificationLevel
import com.beancounter.common.model.ClassificationStandard
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.utils.BcJson
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.PercentUtils
import com.beancounter.position.composite.AssetConfigClient
import com.beancounter.position.composite.PrivateAssetConfigDto
import com.beancounter.position.composite.SubAccountDto
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate

/** The clients svc-position reads bc-data through, answering from one history and what bc-data served for it. */
class ServedHistory {
    lateinit var history: JsonNode

    val trns =
        mock<TrnService>(stubOnly = true) {
            on { query(any<Portfolio>(), any()) } doAnswer { served("trns", it.getArgument<Portfolio>(0).id) }
            on { queryProposedCash(any(), any()) } doAnswer { served("proposedCash", it.getArgument(0)) }
        }
    val prices =
        mock<PriceService>(stubOnly = true) {
            on { getPrices(any(), anyOrNull()) } doAnswer { closing(it.getArgument(0)) }
            on { getBulkPrices(any(), anyOrNull()) } doAnswer { charted(it.getArgument(0)) }
            on { ensureHistory(any(), anyOrNull()) } doAnswer { EnsureHistoryResponse(0) }
        }
    val fx =
        mock<FxService>(stubOnly = true) {
            on { getRates(any(), anyOrNull()) } doAnswer {
                val request = it.getArgument<FxRequest>(0)
                FxResponse(FxPairResults(rates(ratesOn(request.rateDate), request.pairs)))
            }
            on { getBulkRates(any(), anyOrNull()) } doAnswer { chartedRates(it.getArgument(0)) }
        }
    val static =
        mock<StaticService>(stubOnly = true) {
            on { getCurrency(any()) } doAnswer { Currency(it.getArgument(0)) }
        }
    val classifications =
        mock<ClassificationClient>(stubOnly = true) {
            on { getClassifications(any()) } doAnswer { sectors() }
        }
    val marketData =
        mock<MarketDataClient>(stubOnly = true) {
            on { getClassifications(any()) } doAnswer { classification(it.getArgument(0)) }
            on { getExposures(any()) } doAnswer { exposures(it.getArgument(0)) }
        }
    val accounts =
        mock<AssetConfigClient>(stubOnly = true) { on { findAll() } doAnswer { standaloneAccounts() } }

    private fun served(
        what: String,
        portfolioId: String
    ): TrnResponse = BcJson.objectMapper.treeToValue(history["served"][what][portfolioId], TrnResponse::class.java)

    /** bc-data leaves out an asset it has no price for, and gives no close before as 0. */
    private fun closing(request: PriceRequest): PriceResponse {
        if (request.date != history["asAt"].asString()) return PriceResponse(emptyList())
        val assets = servedAssets()
        return PriceResponse(
            request.assets.map { assets.getValue(it.assetId) }.mapNotNull { asset ->
                priceOf(asset, history["prices"])?.let { close ->
                    val before = priceOf(asset, history["previousPrices"]) ?: BigDecimal.ZERO
                    val change = if (before.signum() == 0) BigDecimal.ZERO else close - before
                    MarketData(
                        asset,
                        LocalDate.parse(request.date),
                        close,
                        previousClose = before,
                        change = change,
                        changePercent = PercentUtils().percent(change, before)
                    )
                }
            }
        )
    }

    /**
     * A date the history gives no prices for has the last ones before it, as bc-data does. Its closes are
     * on today's share basis, with what a share held on each date has since become.
     */
    private fun charted(request: BulkPriceRequest): BulkPriceResponse {
        val assets = request.assets.map { servedAssets().getValue(it.assetId) }
        val factors =
            request.dates.associateWith { date ->
                assets.associate { it.id to request.splitsAfter(date, it.id) }
            }
        return BulkPriceResponse(
            request.dates.associateWith { date ->
                val point = lastOn(date)
                assets.mapNotNull { asset ->
                    priceOf(asset, point?.get("prices"))?.let { traded ->
                        val basis = request.splitsAfter(point?.get("date")?.asString() ?: date, asset.id)
                        MarketData(asset, LocalDate.parse(date), traded.divide(basis, MathContext.DECIMAL128))
                    }
                }
            },
            factors
        )
    }

    /** What one share of the asset held on [date] has become since. */
    private fun BulkPriceRequest.splitsAfter(
        date: String,
        assetId: String
    ): BigDecimal =
        splits[assetId]
            .orEmpty()
            .filter { it.date > LocalDate.parse(date) }
            .fold(BigDecimal.ONE) { shares, split -> shares * split.factor }

    private fun chartedRates(request: BulkFxRequest): BulkFxResponse =
        BulkFxResponse(
            request.dates.associateWith { date -> FxPairResults(rates(lastOn(date)?.get("rates"), request.pairs)) }
        )

    private fun ratesOn(date: String): JsonNode? =
        if (date == DateUtils.TODAY || date >= history["asAt"].asString()) {
            history["rates"]
        } else {
            lastOn(date)?.get("rates")
        }

    private fun lastOn(date: String): JsonNode? =
        history["series"].values().lastOrNull { it["date"].asString() <= date }

    private fun rates(
        given: JsonNode?,
        pairs: Collection<IsoCurrencyPair>
    ): Map<IsoCurrencyPair, FxRate> =
        pairs
            .mapNotNull { pair ->
                given?.get(pair.from)?.decimal(pair.to)?.let {
                    pair to FxRate(Currency(pair.from), Currency(pair.to), it)
                }
            }.toMap()

    private fun priceOf(
        asset: Asset,
        prices: JsonNode?
    ): BigDecimal? = if (asset.market.code in WORTH_ONE_A_UNIT) BigDecimal.ONE else prices?.decimal(asset.code)

    private fun servedAssets(): Map<String, Asset> =
        history["portfolios"]
            .values()
            .flatMap { served("trns", it["id"].asString()).data.assets.entries }
            .associate { it.toPair() }

    private fun sectors() =
        BulkClassificationResponse(
            history["assets"].properties().associate { (id, asset) ->
                id to AssetClassificationSummary(id, asset["sector"]?.takeUnless { it.isNull }?.asString())
            }
        )

    private fun classification(assetId: String): List<AssetClassification> =
        listOfNotNull(
            history["assets"][assetId]["sector"]?.takeUnless { it.isNull }?.asString()?.let {
                AssetClassification(
                    id = "$assetId-$it",
                    asset = servedAssets().getValue(assetId),
                    standard = STANDARD,
                    item = sector(it),
                    level = ClassificationLevel.SECTOR,
                    source = STANDARD.id
                )
            }
        )

    private fun exposures(assetId: String): List<AssetExposure> =
        history["assets"][assetId]["sectorWeights"]
            ?.properties()
            .orEmpty()
            .map { (name, weight) ->
                AssetExposure(
                    id = "$assetId-$name",
                    asset = servedAssets().getValue(assetId),
                    standard = STANDARD,
                    item = sector(name),
                    weight = BigDecimal(weight.asString())
                )
            }

    private fun standaloneAccounts(): List<PrivateAssetConfigDto> =
        history["standaloneAccounts"].values().map { account ->
            val currency = account["currency"].asString()
            PrivateAssetConfigDto(
                assetId = account["id"].asString(),
                currency = currency,
                rentalCurrency = currency,
                subAccounts =
                    account["balances"].properties().map { (code, balance) ->
                        SubAccountDto(code, balance = BigDecimal(balance.asString()))
                    }
            )
        }

    private companion object {
        /** A unit of cash, or of an account its owner states the balance of, is one of its currency. */
        val WORTH_ONE_A_UNIT = setOf("CASH", "PRIVATE")
        val STANDARD = ClassificationStandard("PROOF", "PROOF", "Proof")

        fun sector(name: String) =
            ClassificationItem(name, STANDARD, level = ClassificationLevel.SECTOR, code = name, name = name)

        fun JsonNode.decimal(field: String): BigDecimal? =
            this[field]
                ?.takeUnless {
                    it.isNull
                }?.let { BigDecimal(it.asString()) }
    }
}