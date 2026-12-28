package com.beancounter.marketdata.assets.owned

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetTraits
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.admin.AssetCascadeDeleter
import com.beancounter.marketdata.portfolio.PortfolioAccessControl
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Component

/**
 * Deletes the caller's own assets with all that depends on them, transactions included. Joins the
 * caller's transaction.
 *
 * A portfolio of someone else can hold such an asset, or settle its cash to it. While the caller may
 * not change that portfolio its transactions stay as they are, so the asset stays too.
 */
@Component
class OwnedAssetDeleter(
    private val assetRepository: AssetRepository,
    private val assetCascadeDeleter: AssetCascadeDeleter,
    private val trnRepository: TrnRepository,
    private val accessControl: PortfolioAccessControl
) {
    /** All of [assets], or none: refused (400) when one is still used elsewhere. */
    fun delete(assets: Collection<Asset>) {
        assets.forEach(::requireNotUsedElsewhere)
        assets.forEach {
            assetCascadeDeleter.deleteDependents(it.id)
            assetRepository.delete(it)
        }
    }

    private fun requireNotUsedElsewhere(asset: Asset) {
        if (!trnRepository.findPortfoliosUsing(asset.id).all(accessControl::canWrite)) {
            throw BusinessException(
                "Asset ${AssetTraits.ownedCode(asset.code)} is still used elsewhere, so it cannot be deleted"
            )
        }
    }
}