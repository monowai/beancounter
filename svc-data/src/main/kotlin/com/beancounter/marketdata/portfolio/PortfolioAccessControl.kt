package com.beancounter.marketdata.portfolio

import com.beancounter.auth.model.AuthConstants
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.registration.SystemUserService
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service

/**
 * Access-control checks for portfolios.
 *
 * A portfolio is viewable by the SYSTEM account, its owner, or any user
 * holding an ACTIVE [com.beancounter.common.model.PortfolioShare] over it.
 * Writes that honour the share level use [canWrite].
 */
@Service
class PortfolioAccessControl(
    private val systemUserService: SystemUserService,
    private val portfolioShareRepository: PortfolioShareRepository
) {
    fun canView(portfolio: Portfolio): Boolean =
        isViewable(
            systemUserService.getOrThrow(),
            portfolio
        )

    /** As [canView], and false when there is no caller, as on a stream consumer's thread. */
    fun callerCanView(portfolio: Portfolio): Boolean =
        SecurityContextHolder.getContext().authentication != null && canView(portfolio)

    fun isViewable(
        systemUser: SystemUser,
        portfolio: Portfolio
    ): Boolean = allows(systemUser, portfolio) { true }

    /**
     * Whether the caller may change [portfolio]'s transactions: SYSTEM, the owner, or an
     * ACTIVE share with [ShareAccessLevel.FULL]. A VIEW share can read but not write.
     */
    fun canWrite(portfolio: Portfolio): Boolean = isWritable(systemUserService.getOrThrow(), portfolio)

    /** As [canWrite], for [systemUser]. Needs no caller, so stream consumers can ask it. */
    fun isWritable(
        systemUser: SystemUser,
        portfolio: Portfolio
    ): Boolean = allows(systemUser, portfolio) { it.accessLevel == ShareAccessLevel.FULL }

    /** [portfolio], which the caller can see, when they may change it. Refused (403) otherwise. */
    fun requireWrite(portfolio: Portfolio): Portfolio {
        if (!canWrite(portfolio)) throw ForbiddenException("You cannot change portfolio ${portfolio.code}")
        return portfolio
    }

    /** Whether the caller is [portfolio]'s owner, or SYSTEM. */
    fun isOwner(portfolio: Portfolio): Boolean = allows(systemUserService.getOrThrow(), portfolio) { false }

    /** As [requireWrite], for what only the owner (or SYSTEM) may do. */
    fun requireOwner(portfolio: Portfolio): Portfolio {
        requireWrite(portfolio)
        if (!isOwner(portfolio)) {
            throw ForbiddenException("Only its owner can delete portfolio ${portfolio.code}")
        }
        return portfolio
    }

    /** SYSTEM and the owner always; otherwise an ACTIVE share that also meets [shareAllows]. */
    private fun allows(
        systemUser: SystemUser,
        portfolio: Portfolio,
        shareAllows: (PortfolioShare) -> Boolean
    ): Boolean {
        if (systemUser.id == AuthConstants.SYSTEM || portfolio.owner.id == systemUser.id) {
            return true
        }
        return portfolioShareRepository
            .findByPortfolioAndSharedWith(portfolio, systemUser)
            .filter { it.status == ShareStatus.ACTIVE && shareAllows(it) }
            .isPresent
    }
}