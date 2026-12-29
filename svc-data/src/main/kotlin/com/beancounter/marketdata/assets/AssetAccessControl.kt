package com.beancounter.marketdata.assets

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service

/**
 * Access-control checks for user-owned (private) assets.
 *
 * Writes are owner-only ([verifyOwnership]). Reads additionally allow any
 * user holding an ACTIVE portfolio share over a portfolio with transactions
 * for the asset ([verifyReadAccess]) — this is what lets a shared-plan
 * viewer resolve pension/policy configs without owning the asset.
 * Lists, searches and changes take public assets and the caller's own ([isPublicOrOwn]).
 */
@Service
class AssetAccessControl(
    private val assetRepository: AssetRepository,
    private val systemUserService: SystemUserService,
    private val trnRepository: TrnRepository,
    private val portfolioShareRepository: PortfolioShareRepository
) {
    /**
     * Verify the current user owns the specified asset.
     */
    fun verifyOwnership(assetId: String) {
        val user = activeUser()
        val asset = findAsset(assetId)
        if (asset.systemUser?.id != user.id) {
            throw BusinessException(NOT_OWNED)
        }
    }

    /**
     * Read-only counterpart to [verifyOwnership]. Allows the asset owner OR
     * any user with an ACTIVE portfolio share covering a portfolio that holds
     * transactions for this asset. Write paths must still call
     * [verifyOwnership].
     */
    fun verifyReadAccess(assetId: String) {
        val user = activeUser()
        if (!isOpenTo(findAsset(assetId), user)) {
            throw BusinessException("Asset not accessible to current user")
        }
    }

    /**
     * Whether [asset] is public or the caller's own. A service token, and work with no caller such as a price
     * refresh or an import from the queue, may use any.
     */
    fun isPublicOrOwn(asset: Asset): Boolean =
        asset.systemUser == null ||
            SecurityContextHolder.getContext().authentication == null ||
            systemUserService.isServiceAccount() ||
            asset.systemUser?.id == systemUserService.getActiveUser()?.id

    /** Whether [asset], looked up by its code, may be answered: public, the caller's own or shared with them. */
    fun mayRead(asset: Asset): Boolean =
        isPublicOrOwn(asset) || systemUserService.getActiveUser()?.let { isOpenTo(asset, it) } == true

    /** Refuses a change to another user's asset. */
    fun verifyPublicOrOwn(asset: Asset) {
        if (!isPublicOrOwn(asset)) throw BusinessException(NOT_OWNED)
    }

    /** Refuses a user who names anyone but themselves as the owner of an asset; a service token may name any. */
    fun verifyOwnerNamed(ownerId: String) {
        if (ownerId.isBlank() || systemUserService.isServiceAccount()) return
        if (ownerId != systemUserService.getOrThrow().id) {
            throw ForbiddenException("An asset can only be made for yourself.")
        }
    }

    private fun isOpenTo(
        asset: Asset,
        user: SystemUser
    ): Boolean = asset.systemUser?.id == user.id || hasSharedPortfolioReadAccess(asset, user)

    private fun activeUser(): SystemUser =
        systemUserService.getActiveUser()
            ?: throw BusinessException(SystemUserService.USER_NOT_AUTHENTICATED)

    private fun findAsset(assetId: String) =
        assetRepository.findById(assetId).orElseThrow {
            NotFoundException("Asset not found: $assetId")
        }

    /** Only the owner's portfolios open their asset: anyone can record another's asset in a portfolio they share. */
    private fun hasSharedPortfolioReadAccess(
        asset: Asset,
        user: SystemUser
    ): Boolean {
        val sharedPortfolioIds =
            portfolioShareRepository
                .findBySharedWithAndStatus(
                    user,
                    ShareStatus.ACTIVE
                ).mapNotNull { it.portfolio }
                .filter { it.owner.id == asset.systemUser?.id }
                .map { it.id }
                .toSet()
        if (sharedPortfolioIds.isEmpty()) return false
        val assetIdsInSharedPortfolios =
            trnRepository
                .findDistinctAssetIdsByPortfolioIds(sharedPortfolioIds)
                .toSet()
        return asset.id in assetIdsInSharedPortfolios
    }

    companion object {
        /** What a caller is told when they act on an owned asset that is not theirs. */
        const val NOT_OWNED = "Asset not owned by current user"
    }
}