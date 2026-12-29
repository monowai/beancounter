package com.beancounter.marketdata.payslip

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.portfolio.PortfolioAccessControl
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Finds a payslip's legs and portfolio for the caller and checks a request. A payslip is its
 * owner's alone: a share of the portfolio does not open it, and anyone else gets a 404.
 */
@Service
class PayslipAccess(
    private val trnRepository: TrnRepository,
    private val portfolioRepository: PortfolioRepository,
    private val accessControl: PortfolioAccessControl,
    private val assetFinder: AssetFinder,
    private val payslipCalendar: PayslipCalendar,
    private val systemUserService: SystemUserService
) {
    /** The caller's own portfolios, inactive ones included: payslips are listed from these. */
    fun ownPortfolioIds(): List<String> = portfolioRepository.findByOwner(systemUserService.getOrThrow()).map { it.id }

    /** Not found when there are no legs or any sits in a portfolio that is not the caller's. */
    fun ownLegs(key: PayslipKey): List<Trn> {
        val legs =
            trnRepository
                .findByCallerRefProviderAndCallerRefBatch(PayslipLegs.PROVIDER, key.batch)
                .filter { PayslipKey.of(it) == key }
        if (legs.isEmpty() || !legs.all { isOwn(it.portfolio) }) {
            throw NotFoundException(NOT_FOUND)
        }
        return legs
    }

    /** The portfolio a payslip is recorded in: not found unless it is the caller's. */
    fun ownPortfolio(portfolioId: String): Portfolio =
        portfolioRepository
            .findById(portfolioId)
            .filter(::isOwn)
            .orElseThrow { NotFoundException("Portfolio not found: $portfolioId") }

    private fun isOwn(portfolio: Portfolio) = portfolio.owner.id == systemUserService.getOrThrow().id

    /** The portfolio a statement is read into, which a user with a full share may do for its owner. */
    fun writablePortfolio(portfolioId: String): Portfolio {
        val portfolio =
            portfolioRepository
                .findById(portfolioId)
                .filter { accessControl.canView(it) }
                .orElseThrow { NotFoundException("Portfolio not found: $portfolioId") }
        if (!accessControl.canWrite(portfolio)) {
            throw ForbiddenException("You cannot change portfolio ${portfolio.code}")
        }
        return portfolio
    }

    /** Throws [BusinessException] (400) when the portfolio's owner already has a payslip for [payDate]. */
    fun requireNewPayDate(
        portfolio: Portfolio,
        payDate: LocalDate
    ) {
        if (payslipCalendar.recorded(portfolio.owner.id, payDate)) {
            throw BusinessException("A payslip for $payDate is already recorded")
        }
    }

    /**
     * Throws [BusinessException] (400) for a non-positive gross, a negative amount, or a cash or
     * CPF asset that does not exist or belongs to another user. Returns the cash asset's
     * currency, which every leg carries.
     */
    fun currency(
        portfolio: Portfolio,
        request: PayslipRequest
    ): String {
        val problem =
            when {
                request.grossSalary.signum() <= 0 -> "Gross salary must be greater than zero"
                request.tax.signum() < 0 -> "Tax cannot be negative"
                request.employeeContribution.signum() < 0 -> "Employee contribution cannot be negative"
                request.buckets.values.any { it.signum() < 0 } -> "CPF contributions cannot be negative"
                else -> null
            }
        if (problem != null) throw BusinessException(problem)
        request.cpfAssetId?.let { usableAsset(portfolio, it) }
        return accountCurrency(portfolio, request.cashAssetId)
    }

    /**
     * The currency of the cash asset [cashAssetId]. Throws [BusinessException] (400) when it does
     * not exist or belongs to a user other than the portfolio's owner.
     */
    fun accountCurrency(
        portfolio: Portfolio,
        cashAssetId: String
    ): String {
        val cash = usableAsset(portfolio, cashAssetId)
        return (cash.accountingType?.currency ?: cash.market.currency).code
    }

    /**
     * A shared asset (no owner) or one of the portfolio owner's own. Another user's asset
     * answers the same as a missing one, so its id is not confirmed to exist.
     */
    private fun usableAsset(
        portfolio: Portfolio,
        assetId: String
    ): Asset {
        val asset = assetFinder.findOrNull(assetId)
        val owner = asset?.systemUser
        if (asset == null || (owner != null && owner.id != portfolio.owner.id)) {
            throw BusinessException("Asset $assetId does not exist")
        }
        return asset
    }

    companion object {
        const val NOT_FOUND = "Payslip not found"
    }
}