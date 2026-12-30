package com.beancounter.marketdata.assets

import com.beancounter.client.Assets
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.AssetUpdateResponse
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ConflictException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.assets.enrichment.DefaultEnricher
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.assets.enrichment.PrivateMarketEnricher
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.price.MarketDataService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Lazy
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * Asset CRUD functionality.
 */
@Service
@Import(
    DefaultEnricher::class,
    MarketDataService::class
)
@Transactional
class AssetService(
    private val enrichmentFactory: EnrichmentFactory,
    private val assetRepository: AssetRepository,
    private val marketService: MarketService,
    private val keyGenUtils: KeyGenUtils,
    private val assetFinder: AssetFinder,
    // @Lazy breaks the construction cycle: AssetService → AssetMarketVerifier →
    // AssetSearchService → MdFactory → Alpha* → AssetService. The verifier is only
    // touched on the create path, so a lazy proxy is resolved well after startup.
    @Lazy private val assetMarketVerifier: AssetMarketVerifier,
    transactionManager: PlatformTransactionManager
) : Assets {
    // New transaction template for recovery lookups after constraint violations
    private val newTxTemplate =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    fun enrich(asset: Asset): Asset {
        // A user's own asset is what they entered. No provider knows more of it, and to build it again loses that.
        if (asset.systemUser != null) return asset
        val enricher = enrichmentFactory.getEnricher(asset.market)
        if (enricher.canEnrich(asset)) {
            val enriched =
                enricher.enrich(
                    asset.id,
                    asset.market,
                    AssetInput(
                        asset.market.code,
                        asset.code,
                        category = asset.category.uppercase(),
                        currency = asset.accountingType?.currency?.code ?: asset.market.currency.code
                    )
                )
            assetRepository.save(enriched)
            return enriched
        }
        return asset
    }

    override fun handle(assetRequest: AssetRequest): AssetUpdateResponse {
        val assets =
            assetRequest.data
                .mapValues { (_, assetInput) -> create(assetInput) }
        return AssetUpdateResponse(assets)
    }

    override fun backFillEvents(assetId: String) {
        TODO("Not yet implemented")
    }

    override fun find(assetId: String): Asset = assetFinder.find(assetId)

    fun findOrCreate(assetInput: AssetInput): Asset {
        val localAsset = assetFinder.findLocally(assetInput)
        if (localAsset != null) {
            return localAsset
        }
        val market = marketService.getMarket(assetInput.market)
        val eAsset =
            enrichmentFactory.getEnricher(market).enrich(
                id = keyGenUtils.format(UUID.randomUUID()),
                market = market,
                assetInput = assetInput
            )
        if (marketService.canPersist(market)) {
            return try {
                // saveAndFlush forces an immediate flush so AssetEntityListener
                // (@PostPersist / @PostUpdate) fires inline and rehydrates the
                // managed instance's `@Transient` fields. Plain save() defers the
                // flush to transaction commit, so callers inside @Transactional
                // boundaries would see a null `market`.
                assetRepository.saveAndFlush(eAsset)
            } catch (_: DataIntegrityViolationException) {
                // Race condition: another request created this asset concurrently
                // Use new transaction as current one is marked for rollback
                newTxTemplate.execute {
                    assetFinder.findLocally(assetInput)
                } ?: throw BusinessException("Unable to resolve asset ${assetInput.code}")
            }
        }
        throw BusinessException("Unable to resolve asset ${assetInput.code}")
    }

    fun resolveAsset(priceAsset: PriceAsset): Asset? {
        // findOrNull/findLocally, not find: an unresolvable entry in a price request is
        // routine, and catching AssetFinder's exception left this transaction marked
        // rollback-only — the whole batch then 500'd at commit (#1088).
        val asset =
            if (priceAsset.assetId.isNotBlank()) {
                assetFinder.findOrNull(priceAsset.assetId)
            } else {
                assetFinder.findLocally(AssetInput(priceAsset.market, priceAsset.code))
            }
        if (asset == null) {
            log.warn(
                "Could not resolve asset: market={}, code={}, id={}",
                priceAsset.market,
                priceAsset.code,
                priceAsset.assetId
            )
        }
        return asset
    }

    fun resolveAssets(priceRequest: PriceRequest): PriceRequest {
        // Two-stage resolution: prefer bulk lookup by assetId (cheap, single
        // round-trip), then fall back to market+code lookup for entries whose
        // caller only supplied the ticker. The svc-agent `getCurrentPrice`
        // tool, for example, sends `PriceAsset(market, code)` with no id
        // (see DATA-4G: phantom Asset(id=code) propagated into the persistence
        // path and crashed the async save).
        val assetIds =
            priceRequest.assets
                .map { it.assetId }
                .filter { it.isNotBlank() }
        val byId = assetRepository.findAllById(assetIds).associateBy { it.id }

        val resolvedAssets =
            priceRequest.assets.map { priceAsset ->
                if (priceAsset.resolvedAsset != null) return@map priceAsset
                val byIdMatch = byId[priceAsset.assetId]
                val asset =
                    byIdMatch
                        ?: if (priceAsset.market.isNotBlank() && priceAsset.code.isNotBlank()) {
                            // findLocally returns null for an unknown market rather than
                            // throwing, so there is nothing left to catch here (#1088).
                            assetFinder.findLocally(
                                AssetInput(priceAsset.market, priceAsset.code)
                            )
                        } else {
                            null
                        }
                if (asset != null) {
                    priceAsset.resolvedAsset = asset
                }
                priceAsset
            }
        val resolvedCount = resolvedAssets.count { it.resolvedAsset != null }
        if (resolvedCount < priceRequest.assets.size) {
            log.warn(
                "Resolved {} of {} assets from database",
                resolvedCount,
                priceRequest.assets.size
            )
        }
        return priceRequest.copy(assets = resolvedAssets)
    }

    private fun create(assetInput: AssetInput): Asset {
        val foundAsset = assetFinder.findLocally(assetInput)
        return if (foundAsset == null) {
            // Is the market supported?
            val market = marketService.getMarket(assetInput.market, false)
            // Fill in missing asset attributes
            val asset =
                enrichmentFactory
                    .getEnricher(market)
                    .enrich(
                        id = keyGenUtils.id,
                        market = market,
                        assetInput = assetInput
                    )
            // Reject a phantom on the wrong exchange (e.g. a USD-on-LSE ETF entered
            // as US) before it is persisted unpriceable. Fail-open — only rejects
            // when the ticker is positively listed on other markets, not this one.
            assetMarketVerifier.verify(assetInput.code, market, asset.name)
            try {
                // saveAndFlush — see findOrCreate above for rationale.
                assetRepository.saveAndFlush(asset)
            } catch (_: DataIntegrityViolationException) {
                existing(asset, assetInput)
            }
        } else {
            foundAsset
        }
    }

    /**
     * The asset that has the code of [asset], which could not be saved. For a market's asset another request
     * created it meanwhile. A private asset the caller makes, naming no owner, is refused instead: the code is
     * that of another they have.
     */
    private fun existing(
        asset: Asset,
        assetInput: AssetInput
    ): Asset {
        // Use new transaction as current one is marked for rollback
        val existing =
            newTxTemplate.execute {
                assetRepository.findByMarketCodeAndCode(asset.marketCode, asset.code).orElse(null)
            } ?: throw BusinessException("Unable to resolve asset ${assetInput.code}")
        if (asset.marketCode == PrivateMarketEnricher.ID && assetInput.owner.isBlank()) {
            throw ConflictException(
                "You already have an asset with the code ${assetInput.code.uppercase()}. Use another name or code."
            )
        }
        return existing
    }

    companion object {
        private val log = LoggerFactory.getLogger(AssetService::class.java)
    }
}