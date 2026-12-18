package com.beancounter.marketdata.classification.enricher

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory

/**
 * Enriches an asset with sector/industry classification and (for ETFs) weighted sector exposures
 * from a market-data provider.
 *
 * Implementations are provider-specific (AlphaVantage, EODHD). The active provider is selected by
 * [ClassificationEnricherConfig] and injected wherever enrichment is consumed.
 */
interface ClassificationEnricher {
    /** True when this asset is an equity or ETF that can carry classification data. */
    fun canEnrich(asset: Asset): Boolean

    /** True when this asset is an ETF (exposure-weighted, multi-sector). */
    fun isEtf(asset: Asset): Boolean

    /** True when this asset is an equity (single sector/industry). */
    fun isEquity(asset: Asset): Boolean

    /** Fetch and persist classification data. See [EnrichmentResult] for the possible outcomes. */
    fun enrichClassification(asset: Asset): EnrichmentResult

    /**
     * The enricher that answers for [asset]. A chain names the delegate it routes to, so a
     * refresh run that hits one provider's rate limit stops only that provider.
     */
    fun providerFor(asset: Asset): ClassificationEnricher = this

    companion object {
        val EQUITY_CATEGORIES = setOf("EQUITY", "COMMON STOCK")

        /**
         * Fund-like categories that can carry pooled sector exposures.
         *
         * `MUTUAL FUND` is included because providers routinely type exchange-traded funds that
         * way — kauri categorises VanEck's US-listed `SMOT` (a NASDAQ ETF whose sector weights
         * AlphaVantage serves today) as `MUTUAL FUND`, as well as `EIMI` and the LSE/LON `SMOT`
         * listings. Excluding the category meant those funds were never even asked about.
         */
        val ETF_CATEGORIES = setOf("ETF", "EXCHANGE TRADED FUND", AssetCategory.MUTUAL_FUND)

        fun categoryCanEnrich(asset: Asset): Boolean {
            val category = asset.category.uppercase()
            return category in EQUITY_CATEGORIES || category in ETF_CATEGORIES
        }

        fun categoryIsEtf(asset: Asset): Boolean = asset.category.uppercase() in ETF_CATEGORIES

        fun categoryIsEquity(asset: Asset): Boolean = asset.category.uppercase() in EQUITY_CATEGORIES
    }
}