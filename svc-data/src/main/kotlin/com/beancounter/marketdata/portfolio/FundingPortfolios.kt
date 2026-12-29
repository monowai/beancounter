package com.beancounter.marketdata.portfolio

import com.beancounter.common.model.SystemUser
import org.springframework.stereotype.Component

/** Finds the portfolio that funds another's trades. Both have the same owner; a share does not count. */
@Component
class FundingPortfolios(
    private val portfolioRepository: PortfolioRepository,
    private val accessControl: PortfolioAccessControl
) {
    /** Whether the caller may have [id] fund a portfolio of [owner]: it is [owner]'s, and they may write to it. */
    fun mayUse(
        id: String,
        owner: SystemUser
    ): Boolean =
        portfolioRepository
            .findById(id)
            .filter { it.owner.id == owner.id && accessControl.canWrite(it) }
            .isPresent
}