package com.beancounter.marketdata.providers.custom

import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.price.MarketDataRepo
import com.beancounter.marketdata.providers.MarketDataPriceProvider
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Investment assets that are unique to the user - Real Estate, Art, and other assets that can not be priced by
 * an external market data provider
 *
 * @author mikeh
 * @since 2021-12-01
 */
@Service
class PrivateMarketDataProvider(
    val marketDataRepo: MarketDataRepo,
    val dateUtils: DateUtils
) : MarketDataPriceProvider {
    private val cashUtils = CashUtils()

    // Accounts and POLICY (retirement fund) assets are treated like cash - always price = 1
    private fun isCashLike(asset: Asset): Boolean =
        cashUtils.isCash(asset) || asset.assetCategory.id == AssetCategory.POLICY

    /** Null when nobody has said what [asset] is worth: a price of zero would say it is worth nothing. */
    private fun resolvePrice(
        asset: Asset,
        closest: MarketData?,
        defaultPrice: BigDecimal
    ): MarketData? {
        val close = if (isCashLike(asset)) BigDecimal.ONE else closest?.close ?: defaultPrice
        return close.takeIf { it.signum() > 0 }?.let { MarketData(asset, priceDate, close = it) }
    }

    /**
     * DATA-6G: this provider runs on every `POST /api/prices` call that includes a
     * PRIVATE-market asset (real estate, art, accounts, policies) - not just the
     * market-closed fallback the sibling fix in `MarketDataPriceProcessor` covers.
     * It used to issue one `findTop1By...LessThanEqual` query per asset needing a
     * carried-forward price; the lookup for the whole request is now a single
     * batched query.
     */
    override fun getMarketData(priceRequest: PriceRequest): List<MarketData> {
        val assets = priceRequest.assets.mapNotNull { it.resolvedAsset }
        if (assets.isEmpty()) return emptyList()

        val lookupAssets = assets.filterNot(::isCashLike)
        val closestByAssetId =
            if (lookupAssets.isEmpty()) {
                emptyMap()
            } else {
                marketDataRepo
                    .findLatestByAssetInAndPriceDateLessThanEqual(lookupAssets, priceDate)
                    .associateBy { it.asset.id }
            }

        return assets.mapNotNull { asset ->
            resolvePrice(asset, closestByAssetId[asset.id], priceRequest.closePrice)
        }
    }

    override fun getId(): String = ID

    override fun isMarketSupported(market: Market): Boolean =
        getId().equals(
            market.code,
            ignoreCase = true
        )

    val priceDate: LocalDate
        get() = dateUtils.getDate()

    override fun getDate(
        market: Market,
        priceRequest: PriceRequest
    ): LocalDate = dateUtils.getFormattedDate(priceRequest.date)

    override fun backFill(
        asset: Asset,
        fromDate: LocalDate
    ): PriceResponse = throw UnsupportedOperationException("Private market assets do not support backfill requests")

    override fun isApiSupported(): Boolean = false

    companion object {
        const val ID = "PRIVATE"
    }
}