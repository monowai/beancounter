package com.beancounter.marketdata.portfolio

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.broker.BrokerRepository
import com.beancounter.marketdata.currency.CurrencyService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.Locale

/**
 * Adapts PortfolioInput objects to Portfolio objects
 */
@Service
class PortfolioInputAdapter internal constructor(
    private val currencyService: CurrencyService,
    private val keyGenUtils: KeyGenUtils,
    private val brokerRepository: BrokerRepository,
    private val fundingPortfolios: FundingPortfolios
) {
    fun prepare(
        owner: SystemUser,
        portfolios: Collection<PortfolioInput>
    ): Collection<Portfolio> {
        val results: MutableCollection<Portfolio> = mutableListOf()
        for (portfolio in portfolios) {
            results.add(
                prepare(
                    owner,
                    portfolio
                )
            )
        }
        return results
    }

    private fun prepare(
        owner: SystemUser,
        portfolioInput: PortfolioInput
    ): Portfolio {
        log.trace(
            "Creating for {}",
            owner.id
        )
        verifyDefaultBroker(portfolioInput, owner)
        verifyFundingPortfolio(portfolioInput, owner)
        return Portfolio(
            keyGenUtils.id,
            portfolioInput.code.uppercase(Locale.getDefault()),
            portfolioInput.name,
            active = portfolioInput.active,
            currency = currencyService.getCode(portfolioInput.currency),
            base = currencyService.getCode(portfolioInput.base),
            owner = owner,
            cashPortfolioId = portfolioInput.cashPortfolioId,
            defaultBrokerId = portfolioInput.defaultBrokerId
        )
    }

    /**
     * [existing] replaced by [data]. A changed default broker must be one of the portfolio owner's
     * active brokers; one kept as it was stays, even if its broker was deactivated since.
     * The same goes for the funding portfolio, see [verifyFundingPortfolio]. Only the owner can
     * clear that one: from anyone else none sent leaves the owner's choice as it is.
     */
    fun fromInput(
        data: PortfolioInput,
        existing: Portfolio
    ): Portfolio {
        if (data.defaultBrokerId != existing.defaultBrokerId) verifyDefaultBroker(data, existing.owner)
        if (data.cashPortfolioId != existing.cashPortfolioId) verifyFundingPortfolio(data, existing.owner)
        val fundingId =
            data.cashPortfolioId ?: existing.cashPortfolioId?.takeUnless { fundingPortfolios.mayClear(existing) }
        return existing.copy(
            code = data.code.uppercase(Locale.getDefault()),
            name = data.name,
            active = data.active,
            currency = currencyService.getCode(data.currency),
            base = currencyService.getCode(data.base),
            cashPortfolioId = fundingId,
            defaultBrokerId = data.defaultBrokerId
        )
    }

    // A broker the owner does not have, or an inactive one, is refused.
    private fun verifyDefaultBroker(
        portfolioInput: PortfolioInput,
        owner: SystemUser
    ) {
        val brokerId = portfolioInput.defaultBrokerId ?: return
        brokerRepository
            .findByIdAndOwner(brokerId, owner)
            .filter { it.active }
            .orElseThrow { BusinessException("Broker not found or inactive: $brokerId") }
    }

    // One that is not there and one the owner or the caller may not use get the same answer.
    private fun verifyFundingPortfolio(
        portfolioInput: PortfolioInput,
        owner: SystemUser
    ) {
        val fundingId = portfolioInput.cashPortfolioId ?: return
        if (!fundingPortfolios.mayUse(fundingId, owner)) {
            throw BusinessException("Funding portfolio not found: $fundingId")
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(PortfolioInputAdapter::class.java)
    }
}