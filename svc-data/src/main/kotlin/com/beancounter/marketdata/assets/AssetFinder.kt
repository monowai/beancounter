package com.beancounter.marketdata.assets

import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.assets.enrichment.PrivateMarketEnricher
import com.beancounter.marketdata.assets.index.INDEX_MARKET_CODE
import com.beancounter.marketdata.cash.CASH
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import com.beancounter.marketdata.providers.fx.FxPairPriceService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.Locale

/**
 * Handles asset finding operations with built-in hydration.
 * This service can be injected and reused across the application.
 */
@Service
@Transactional
class AssetFinder(
    private val assetRepository: AssetRepository,
    private val marketService: MarketService,
    private val assetCategoryConfig: AssetCategoryConfig,
    private val assetAccessControl: AssetAccessControl
) {
    /**
     * Find an asset by its ID.
     *
     * @param assetId the unique identifier of the asset
     * @return the found asset
     * @throws NotFoundException if the asset is not found
     */
    fun find(assetId: String): Asset =
        assetRepository
            .findById(assetId)
            .orElseThrow { NotFoundException("Asset not found: $assetId") }

    /**
     * Find an asset by its ID, returning null when it does not exist.
     *
     * Callers that treat a miss as a normal outcome (e.g. "is this string an id
     * or a code?") must use this rather than catching [find]'s [NotFoundException]:
     * this class is `@Transactional`, so an exception escaping [find] marks the
     * caller's participating transaction rollback-only. Swallowing it leaves a
     * poisoned transaction that fails at commit with `UnexpectedRollbackException`.
     *
     * @param assetId the unique identifier of the asset
     * @return the found asset, or null if no asset has that id
     */
    fun findOrNull(assetId: String): Asset? =
        assetRepository
            .findById(assetId)
            .orElse(null)

    /**
     * Find an asset locally by market code and asset code.
     *
     * An unknown market code is "not found", not an error — this used to throw out of
     * `marketService.getMarket`, which contradicted the contract below and poisoned the
     * caller's transaction on the way out (#1088).
     *
     * A private asset's code starts with its owner's id, so a caller who names no owner can ask for anyone's.
     * One they may not read is not found.
     *
     * @param assetInput the asset input containing market and code information
     * @return the found asset or null if not found
     */
    fun findLocally(assetInput: AssetInput): Asset? {
        val marketCode = assetInput.market.uppercase(Locale.getDefault())
        val code = assetInput.code

        // Search Local
        val market = marketService.getMarketOrNull(marketCode) ?: return null
        val isPrivate = market.code == PrivateMarketEnricher.ID
        val findCode =
            if (isPrivate) {
                PrivateMarketEnricher.parseCode(SystemUser(assetInput.owner), code)
            } else {
                code.uppercase(Locale.getDefault())
            }
        log.trace("Search for {}/{}", marketCode, code)

        return assetRepository
            .findByMarketCodeAndCode(
                marketCode.uppercase(Locale.getDefault()),
                findCode
            ).filter { !isPrivate || assetInput.owner.isNotBlank() || assetAccessControl.mayRead(it) }
            .orElse(null)
    }

    /**
     * Hydrate an asset by enriching it with market and category information.
     *
     * Kept for the rare case of an Asset constructed in-process (outside
     * JPA) — anything coming out of a repository is already hydrated by
     * [com.beancounter.marketdata.assets.AssetEntityListener]'s `@PostLoad`
     * hook. Prefer the listener; this method exists for callers that mint
     * a fresh `Asset` from a non-DB source.
     */
    fun hydrateAsset(asset: Asset): Asset {
        asset.market = marketService.getMarket(asset.marketCode)
        asset.assetCategory = assetCategoryConfig.resolve(asset.category)
        return asset
    }

    /**
     * Find all assets by market code.
     *
     * @param marketCode the market code to search for
     * @return list of assets for the given market
     */
    fun findByMarketCode(marketCode: String): List<Asset> = assetRepository.findByMarketCode(marketCode)

    /** Every market listing of [code], case ignored; owned, private, cash, FX and index assets excluded. */
    fun findListed(code: String): List<Asset> =
        assetRepository.findByCodeOutside(code.uppercase(Locale.getDefault()), UNLISTED_MARKETS)

    /**
     * Find all active assets for pricing.
     * Excludes inactive assets and those with empty codes.
     *
     * @return list of active assets suitable for price refresh
     */
    fun findActiveAssetsForPricing(): List<Asset> = assetRepository.findActiveAssetsForPricing().use { it.toList() }

    /**
     * Find assets the scheduled price refresh should actually fetch:
     * active, non-private, AND held by at least one user (positive net
     * BUY/ADD - SELL/REDUCE quantity). Skips orphans — assets sold-out,
     * never bought, or never traded — to keep provider quota and Sentry
     * noise focused on tickers people still own.
     */
    fun findHeldAssetsForPricing(): List<Asset> = assetRepository.findHeldAssetsForPricing().use { it.toList() }

    /**
     * Find assets on any watchlist that the scheduled price refresh should fetch. Same
     * filters as [findHeldAssetsForPricing]; watched-only assets have no holdings.
     */
    fun findWatchedAssetsForPricing(): List<Asset> = assetRepository.findWatchedAssetsForPricing().use { it.toList() }

    /**
     * Index benchmark assets refreshed on schedule regardless of holdings.
     */
    fun findActiveIndexAssets(): List<Asset> = assetRepository.findActiveIndexAssets()

    companion object {
        private val log = LoggerFactory.getLogger(AssetFinder::class.java)

        /** Markets that hold no exchange listing: private, cash, FX and index assets. */
        private val UNLISTED_MARKETS =
            setOf(PrivateMarketDataProvider.ID, CASH, FxPairPriceService.ID, INDEX_MARKET_CODE)
    }
}