package com.beancounter.common.utils

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import org.springframework.stereotype.Service

/**
 * Cash and cash-like asset utilities.
 * Bank (ACCOUNT) and trade settlement (TRADE) accounts hold cash.
 */
@Service
class CashUtils {
    fun isCash(asset: Asset): Boolean = asset.assetCategory.id in cashCategories

    /** [isCash], or on the cash market: an asset there can come without its category. */
    fun isCashOrOnCashMarket(asset: Asset): Boolean = asset.market.code == CASH_MARKET || isCash(asset)

    private companion object {
        const val CASH_MARKET = "CASH"
        val cashCategories = setOf(AssetCategory.CASH, AssetCategory.ACCOUNT, AssetCategory.TRADE)
    }
}