package com.beancounter.marketdata.portfolio

import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import org.springframework.stereotype.Component

/** Finds the portfolio that funds another's trades, for as long as that one's owner may use it. */
@Component
class FundingPortfolios(
    private val portfolioRepository: PortfolioRepository,
    private val accessControl: PortfolioAccessControl
) {
    /**
     * The portfolio [id] when [owner] may write to it: their own, or shared in full with them. Null
     * otherwise, and when it is not there. Needs no caller, so stream consumers can ask it.
     */
    fun find(
        id: String,
        owner: SystemUser
    ): Portfolio? = portfolioRepository.findById(id).orElse(null)?.takeIf { accessControl.isWritable(owner, it) }

    /** Whether the caller may have [id] fund a portfolio of [owner]: both must be able to write to it. */
    fun mayUse(
        id: String,
        owner: SystemUser
    ): Boolean = find(id, owner)?.let(accessControl::canWrite) ?: false

    /** Whether the caller may leave [portfolio] without the funding portfolio it has: its owner alone. */
    fun mayClear(portfolio: Portfolio): Boolean = accessControl.isOwner(portfolio)
}