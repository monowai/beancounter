package com.beancounter.marketdata.assets.owned

import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.marketdata.assets.AssetCategoryConfig
import com.beancounter.marketdata.assets.accounting.AccountingTypeService
import com.beancounter.marketdata.currency.CurrencyService
import org.springframework.stereotype.Component

/**
 * Moves an owned asset to the accounting type its update asks for: a category, a currency,
 * or both. Whatever the update leaves out keeps the asset's current value.
 */
@Component
class OwnedAssetAccounting(
    private val accountingTypeService: AccountingTypeService,
    private val currencyService: CurrencyService,
    private val assetCategoryConfig: AssetCategoryConfig
) {
    fun apply(
        asset: Asset,
        assetInput: AssetInput
    ) {
        val newCategoryId = assetInput.category.ifBlank { asset.category }
        val currencyCode = assetInput.currency
        val resolvedCurrency =
            if (currencyCode != null) {
                currencyService.getCode(currencyCode)
            } else {
                asset.accountingType?.currency ?: currencyService.getCode(asset.market.currency.code)
            }
        val newAccountingType =
            accountingTypeService.getOrCreate(
                category = newCategoryId,
                currency = resolvedCurrency
            )
        asset.accountingType = newAccountingType
        asset.category = newAccountingType.category
        val newCategory = assetCategoryConfig.get(newAccountingType.category)
        if (newCategory != null) {
            asset.assetCategory = newCategory
        }
    }
}