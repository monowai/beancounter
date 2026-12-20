package com.beancounter.marketdata.assets.owned

import com.beancounter.common.contracts.AssetUpdateResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetTraits
import com.beancounter.marketdata.assets.AssetAccessControl
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.admin.AssetCascadeDeleter
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.institution.InstitutionService
import com.beancounter.marketdata.registration.SystemUserService
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

/**
 * User-scoped asset management operations.
 * Handles CRUD for assets owned by the authenticated user.
 */
@Service
@Transactional
class OwnedAssetService(
    private val assetRepository: AssetRepository,
    private val systemUserService: SystemUserService,
    private val ownedAssetAccounting: OwnedAssetAccounting,
    private val assetCascadeDeleter: AssetCascadeDeleter,
    private val cacheInvalidationProducer: CacheInvalidationProducer,
    private val institutionService: InstitutionService
) {
    /**
     * Find all assets owned by the current user with a specific category.
     */
    fun findByOwnerAndCategory(category: String): AssetUpdateResponse {
        val user =
            systemUserService.getActiveUser()
                ?: return AssetUpdateResponse(emptyMap())
        val assets = assetRepository.findBySystemUserIdAndCategory(user.id, category.uppercase())
        return AssetUpdateResponse(
            assets.associate { AssetTraits.ownedCode(it.code) to it }
        )
    }

    /**
     * Find all assets owned by the current user (all categories).
     */
    fun findByOwner(): AssetUpdateResponse {
        val user =
            systemUserService.getActiveUser()
                ?: return AssetUpdateResponse(emptyMap())
        val assets = assetRepository.findBySystemUserId(user.id)
        return AssetUpdateResponse(
            assets.associate { AssetTraits.ownedCode(it.code) to it }
        )
    }

    /**
     * Delete an asset owned by the current user.
     * Cascades deletion to associated transactions and market data.
     * @throws NotFoundException if asset not found
     * @throws BusinessException if asset not owned by current user
     */
    fun deleteOwnedAsset(assetId: String) {
        val user =
            systemUserService.getActiveUser()
                ?: throw BusinessException(SystemUserService.USER_NOT_AUTHENTICATED)
        val asset =
            assetRepository.findById(assetId).orElseThrow {
                NotFoundException("Asset not found: $assetId")
            }
        if (asset.systemUser?.id != user.id) {
            throw BusinessException(AssetAccessControl.NOT_OWNED)
        }
        assetCascadeDeleter.deleteDependents(assetId)
        assetRepository.delete(asset)
    }

    /**
     * Update an asset owned by the current user.
     * Allows updating code, name, currency (via accountingType), category and status.
     * @throws NotFoundException if asset not found
     * @throws BusinessException if asset not owned by current user
     */
    fun updateOwnedAsset(
        assetId: String,
        assetInput: AssetInput
    ): Asset {
        val user =
            systemUserService.getActiveUser()
                ?: throw BusinessException(SystemUserService.USER_NOT_AUTHENTICATED)
        val asset =
            assetRepository.findById(assetId).orElseThrow {
                NotFoundException("Asset not found: $assetId")
            }
        if (asset.systemUser?.id != user.id) {
            throw BusinessException(AssetAccessControl.NOT_OWNED)
        }
        // Update allowed fields
        if (assetInput.code.isNotBlank()) {
            // Preserve user prefix when updating code
            val newCode = "${user.id}.${assetInput.code.uppercase()}"
            asset.code = newCode
        }
        assetInput.name?.let { asset.name = it }
        ownedAssetAccounting.apply(asset, assetInput)
        // Update expected return rate for retirement projections
        assetInput.expectedReturnRate?.let { asset.expectedReturnRate = it }
        val performanceChanged =
            assetInput.includeInPerformance != null &&
                assetInput.includeInPerformance != asset.includeInPerformance
        assetInput.includeInPerformance?.let { asset.includeInPerformance = it }
        assetInput.status?.let { asset.status = it }
        val institutionId = institutionService.resolveLink(assetInput.institutionId, asset.institutionId, user)
        if (institutionId != asset.institutionId) {
            // Its place was among its old institution's assets; it joins the new one last.
            asset.valuationOrder = null
        }
        asset.institutionId = institutionId
        // saveAndFlush — AssetEntityListener (@PostUpdate) needs an immediate
        // flush to rehydrate transient fields on the managed instance.
        val saved = assetRepository.saveAndFlush(asset)
        if (performanceChanged) {
            cacheInvalidationProducer.sendAssetEvent(saved.id)
        }
        return saved
    }

    /**
     * Get the current user's ID for asset ownership.
     * @throws BusinessException if user not authenticated
     */
    fun getCurrentOwnerId(): String =
        systemUserService.getActiveUser()?.id
            ?: throw BusinessException(SystemUserService.USER_NOT_AUTHENTICATED)
}