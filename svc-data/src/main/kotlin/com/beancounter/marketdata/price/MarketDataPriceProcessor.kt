package com.beancounter.marketdata.price

import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.MarketData
import com.beancounter.marketdata.price.backfill.PriceBackfillCoordinator
import com.beancounter.marketdata.providers.MarketDataPriceProvider
import com.beancounter.marketdata.providers.MarketDataPriceProvider.Companion.defaultBackfillFrom
import com.beancounter.marketdata.providers.ProviderUtils
import com.beancounter.marketdata.providers.cash.CashProviderService
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Service responsible for processing price requests and orchestrating price retrieval.
 */
@Service
class MarketDataPriceProcessor(
    private val providerUtils: ProviderUtils,
    private val priceService: PriceService,
    private val utilityService: MarketDataUtilityService,
    private val priceBackfillCoordinator: PriceBackfillCoordinator
) {
    private val log = LoggerFactory.getLogger(MarketDataPriceProcessor::class.java)

    /** The async save and its backfill check are best-effort; a failure is logged, not lost. */
    private val asyncSaveFailed =
        CoroutineExceptionHandler { _, e ->
            log.warn("Async price save or backfill check failed: {}", e.message, e)
        }

    /**
     * Immutable data class to hold price results from different sources.
     */
    private data class PriceResults(
        val foundInDb: List<MarketData> = emptyList(),
        val foundOverApi: List<MarketData> = emptyList(),
        val customPrice: List<MarketData> = emptyList()
    ) {
        companion object {
            fun empty() = PriceResults()
        }

        fun addFoundInDb(prices: List<MarketData>): PriceResults = copy(foundInDb = foundInDb + prices)

        fun addNewPrices(
            prices: Collection<MarketData>,
            isApiSupported: Boolean
        ): PriceResults =
            when {
                isApiSupported -> copy(foundOverApi = foundOverApi + prices)
                else -> copy(customPrice = customPrice + prices)
            }

        fun getAllPrices(): List<MarketData> = foundInDb + foundOverApi + customPrice
    }

    /**
     * Immutable data class to hold date cache information.
     */
    private data class DateCache(
        val dates: Map<String, LocalDate>
    ) {
        companion object {
            fun empty() = DateCache(emptyMap())
        }

        fun getDate(timezoneId: String): LocalDate? = dates[timezoneId]

        fun addDate(
            timezoneId: String,
            date: LocalDate
        ): DateCache = copy(dates = dates + (timezoneId to date))
    }

    /**
     * Processes a price request and returns price response.
     */
    fun getPriceResponse(priceRequest: PriceRequest): PriceResponse {
        val byProviders = providerUtils.splitProviders(priceRequest.assets)

        val priceResults =
            byProviders.entries.fold(PriceResults.empty()) { results, (provider, assets) ->
                val priceDate = getPriceDateForProvider(provider, assets, priceRequest)
                val existingPrices = getExistingPrices(provider, assets, priceDate)

                val (foundInDb, remainingAssets) = processExistingPrices(existingPrices, assets)
                if (remainingAssets.isNotEmpty() && provider.isApiSupported()) {
                    log.trace(
                        "Cache miss for {} of {} assets on {} via {} - requesting from API",
                        remainingAssets.size,
                        assets.size,
                        priceDate,
                        provider.getId()
                    )
                }
                val newPrices = getNewPricesFromProvider(remainingAssets, priceDate, provider, priceRequest)

                results
                    .addFoundInDb(foundInDb)
                    .addNewPrices(newPrices, provider.isApiSupported())
            }

        logPriceResults(priceResults)
        saveApiPricesAsync(priceResults.foundOverApi)

        return PriceResponse(priceResults.getAllPrices())
    }

    /**
     * Get the price date for a specific provider and its assets.
     */
    private fun getPriceDateForProvider(
        marketDataProvider: MarketDataPriceProvider,
        assets: Collection<Asset>,
        priceRequest: PriceRequest
    ): LocalDate {
        val dateCache = buildDateCache(marketDataProvider, assets, priceRequest)
        val timezoneId =
            assets
                .first()
                .market.timezone.id
        return dateCache.getDate(timezoneId)
            ?: utilityService.getMarketDate(marketDataProvider, assets.first(), priceRequest)
    }

    /**
     * Build immutable date cache for assets.
     */
    private fun buildDateCache(
        marketDataProvider: MarketDataPriceProvider,
        assets: Collection<Asset>,
        priceRequest: PriceRequest
    ): DateCache =
        assets.fold(DateCache.empty()) { cache, asset ->
            val timezoneId = asset.market.timezone.id
            if (cache.getDate(timezoneId) != null) {
                cache
            } else {
                val date = utilityService.getMarketDate(marketDataProvider, asset, priceRequest)
                cache.addDate(timezoneId, date)
            }
        }

    /**
     * Get existing prices from database or provider.
     */
    private fun getExistingPrices(
        marketDataProvider: MarketDataPriceProvider,
        assets: Collection<Asset>,
        priceDate: LocalDate
    ): List<MarketData> =
        if (marketDataProvider.getId() == CashProviderService.ID) {
            // Cash is constant - get from provider
            getFromProvider(assets.toList(), priceDate, marketDataProvider, PriceRequest()).toList()
        } else {
            // Get from database
            priceService.getMarketData(assets, priceDate)
        }

    /**
     * Process existing prices and return found prices and remaining assets.
     */
    private fun processExistingPrices(
        existingPrices: List<MarketData>,
        assets: Collection<Asset>
    ): Pair<List<MarketData>, List<Asset>> {
        val existingPriceMap = existingPrices.associateBy { it.asset.id }

        val (foundInDb, remainingAssets) =
            assets
                .partition { asset ->
                    existingPriceMap.containsKey(asset.id)
                }.let { (found, remaining) ->
                    val foundPrices =
                        found.mapNotNull { asset ->
                            existingPriceMap[asset.id]?.copy(asset = asset)
                        }
                    Pair(foundPrices, remaining)
                }

        return Pair(foundInDb, remainingAssets)
    }

    /**
     * Get new prices from provider for remaining assets.
     * For API-based providers: an asset without a valid price (market closed/holiday, not traded)
     * falls back to its most recent available price, whatever else was asked for.
     * For custom providers (private assets): returns whatever the provider returns.
     */
    private fun getNewPricesFromProvider(
        remainingAssets: List<Asset>,
        priceDate: LocalDate,
        marketDataProvider: MarketDataPriceProvider,
        priceRequest: PriceRequest
    ): Collection<MarketData> {
        val providerPrices = getFromProvider(remainingAssets, priceDate, marketDataProvider, priceRequest)

        // For non-API providers (private/custom assets), return as-is
        if (!marketDataProvider.isApiSupported()) {
            return providerPrices
        }

        // For API providers, filter to only valid prices (close > 0)
        val validPrices = providerPrices.filter { it.close.signum() > 0 }
        val priced = validPrices.map { it.asset.id }.toSet()
        val unpriced = remainingAssets.filterNot { it.id in priced }

        return if (unpriced.isEmpty()) validPrices else validPrices + latestPrices(unpriced, priceDate)
    }

    /**
     * The most recent available prices of assets the provider had none for. Batched into a single query
     * (DATA-6G) instead of one lookup per asset.
     */
    private fun latestPrices(
        remainingAssets: List<Asset>,
        priceDate: LocalDate
    ): Collection<MarketData> {
        val latestByAssetId = priceService.getLatestMarketData(remainingAssets, priceDate)
        val fallbackPrices =
            remainingAssets.mapNotNull { asset ->
                latestByAssetId[asset.id]?.copy(asset = asset)
            }

        if (fallbackPrices.isNotEmpty()) {
            log.trace(
                "No price on {} - using {} fallback prices from an earlier day",
                priceDate,
                fallbackPrices.size
            )
        }

        return fallbackPrices
    }

    /**
     * Log price results summary.
     */
    private fun logPriceResults(priceResults: PriceResults) {
        if (priceResults.foundInDb.size + priceResults.foundOverApi.size > 1) {
            log.trace(
                "From DB: ${priceResults.foundInDb.size}, " +
                    "from API: ${priceResults.foundOverApi.size}, " +
                    "custom prices: ${priceResults.customPrice.size}"
            )
        }
    }

    /**
     * Save API prices asynchronously.
     *
     * [PriceService.handle] enriches the rows it is given in place, so it gets copies:
     * the caller's response must not change depending on whether the save has run yet.
     */
    private fun saveApiPricesAsync(apiPrices: List<MarketData>) {
        if (apiPrices.isNotEmpty()) {
            val toSave = apiPrices.map { it.copy() }
            CoroutineScope(Dispatchers.IO + asyncSaveFailed).launch {
                // A saved row still without a previousClose has no usable prior row: the
                // asset is new to the store, or its series has a hole wider than a routine
                // closure. Only a backfill can give it a day change; it relinks the row once
                // the history lands. Scheduled here, not in PriceService.handle, because the
                // backfill saves through handle and its first row never has a prior one.
                // The coordinator's in-flight and cooldown guards stop repeat requests.
                priceService
                    .handle(PriceResponse(toSave))
                    .filter { it.previousClose.compareTo(BigDecimal.ZERO) == 0 }
                    .map { it.asset.id }
                    .distinct()
                    .forEach { priceBackfillCoordinator.scheduleBackfill(it, defaultBackfillFrom()) }
            }
        }
    }

    private fun getFromProvider(
        providerAssets: Collection<Asset>,
        priceDate: LocalDate,
        marketDataPriceProvider: MarketDataPriceProvider,
        request: PriceRequest
    ): Collection<MarketData> {
        if (providerAssets.isEmpty()) {
            return emptyList()
        }

        val assetInputs = providerUtils.getInputs(providerAssets.toList())
        val priceRequest =
            PriceRequest(
                priceDate.toString(),
                assets = assetInputs,
                currentMode = request.currentMode,
                closePrice = request.closePrice,
                splits = request.splits
            )
        return marketDataPriceProvider.getMarketData(priceRequest)
    }
}