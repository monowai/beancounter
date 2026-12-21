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
    private val brokerRepository: BrokerRepository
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
     * [existing] replaced by [data]. A default broker must be one of the [caller]'s own active brokers.
     */
    fun fromInput(
        data: PortfolioInput,
        existing: Portfolio,
        caller: SystemUser
    ): Portfolio {
        verifyDefaultBroker(data, caller)
        return existing.copy(
            code = data.code.uppercase(Locale.getDefault()),
            name = data.name,
            active = data.active,
            currency = currencyService.getCode(data.currency),
            base = currencyService.getCode(data.base),
            cashPortfolioId = data.cashPortfolioId,
            defaultBrokerId = data.defaultBrokerId
        )
    }

    // Another user's, an unknown or an inactive broker is refused.
    private fun verifyDefaultBroker(
        portfolioInput: PortfolioInput,
        caller: SystemUser
    ) {
        val brokerId = portfolioInput.defaultBrokerId ?: return
        brokerRepository
            .findByIdAndOwner(brokerId, caller)
            .filter { it.active }
            .orElseThrow { BusinessException("Broker not found or inactive: $brokerId") }
    }

    companion object {
        private val log = LoggerFactory.getLogger(PortfolioInputAdapter::class.java)
    }
}