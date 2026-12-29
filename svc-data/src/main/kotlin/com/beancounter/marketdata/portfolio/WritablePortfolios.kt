package com.beancounter.marketdata.portfolio

import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Portfolio
import org.springframework.stereotype.Component

/**
 * Finds the portfolio a caller wants to change. Everything that changes a portfolio, or what is in
 * it, gets it here: [PortfolioService.find] only says that the caller may look at it.
 *
 * A portfolio the caller cannot see is not found (404); one they may only look at is refused (403).
 */
@Component
class WritablePortfolios(
    private val portfolioService: PortfolioService,
    private val accessControl: PortfolioAccessControl
) {
    fun find(id: String): Portfolio = accessControl.requireWrite(portfolioService.find(id))

    /** As [find], for what only the portfolio's owner may do. */
    fun findOwned(id: String): Portfolio = accessControl.requireOwner(portfolioService.find(id))

    /** Whether the caller may change [portfolio]. */
    fun isWritable(portfolio: Portfolio): Boolean = accessControl.canWrite(portfolio)

    /** [portfolio] when the caller may change it. [missing] is what they are told when they cannot see it. */
    fun check(
        portfolio: Portfolio,
        missing: String
    ): Portfolio {
        if (!accessControl.canView(portfolio)) throw NotFoundException(missing)
        return accessControl.requireWrite(portfolio)
    }
}