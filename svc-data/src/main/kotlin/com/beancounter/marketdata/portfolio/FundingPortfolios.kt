package com.beancounter.marketdata.portfolio

import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import org.springframework.stereotype.Component

/** Finds the portfolio that funds another's trades. Both have the same owner; a share does not count. */
@Component
class FundingPortfolios(
    private val portfolioRepository: PortfolioRepository,
    private val accessControl: PortfolioAccessControl
) {
    /**
     * The portfolio [id] when it is [owner]'s. Null otherwise, and when it is not there. Needs no
     * caller, so stream consumers can ask it.
     */
    fun find(
        id: String,
        owner: SystemUser
    ): Portfolio? = portfolioRepository.findById(id).orElse(null)?.takeIf { it.owner.id == owner.id }

    /** Whether the caller may have [id] fund a portfolio of [owner]: it is [owner]'s, and they may write to it. */
    fun mayUse(
        id: String,
        owner: SystemUser
    ): Boolean = find(id, owner)?.let(accessControl::canWrite) ?: false

    /** Whether the caller may leave [portfolio] without the funding portfolio it has: its owner alone. */
    fun mayClear(portfolio: Portfolio): Boolean = accessControl.isOwner(portfolio)
}