package com.beancounter.common.model

/**
 * Available grouping options for displaying holdings.
 * Determines how positions are grouped in the holdings view.
 */
enum class GroupByPreference {
    ASSET_CLASS,
    SECTOR,
    MARKET_CURRENCY,
    MARKET;

    /** The group [position] falls into. bc-view groups its holdings by the same rules. */
    fun groupKey(position: Position): String {
        val asset = position.asset
        val categoryId = asset.assetCategory.id
        return when (this) {
            ASSET_CLASS -> {
                asset.effectiveReportCategory
            }
            SECTOR -> {
                asset.sector?.ifEmpty { null } ?: UNCLASSIFIED
            }
            // The trade currency, as a PRIVATE market has none of its own. Cash is its own currency.
            MARKET_CURRENCY -> {
                if (categoryId == AssetCategory.CASH) {
                    asset.code
                } else {
                    position.getMoneyValues(Position.In.TRADE).currency.code
                }
            }
            // Bank and trade accounts are held on the PRIVATE market but are cash.
            MARKET -> {
                if (asset.cashLike || categoryId == AssetCategory.TRADE) AssetCategory.CASH else asset.market.code
            }
        }
    }

    companion object {
        const val UNCLASSIFIED: String = "Unclassified"
    }
}