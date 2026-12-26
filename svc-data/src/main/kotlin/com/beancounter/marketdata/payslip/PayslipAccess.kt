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
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Finds a payslip's legs and portfolio for the caller and checks a request. Reads need view
 * access to the portfolio (else 404); writes need [PortfolioAccessControl.canWrite] (else 403).
 */
@Service
class PayslipAccess(
    private val trnRepository: TrnRepository,
    private val portfolioRepository: PortfolioRepository,
    private val accessControl: PortfolioAccessControl,
    private val assetFinder: AssetFinder,
    private val payslipCalendar: PayslipCalendar,
    private val portfolioService: PortfolioService
) {
    /** The caller's portfolios, inactive ones included: payslips are listed from these. */
    fun viewablePortfolioIds(): List<String> = portfolioService.portfolios(includeInactive = true).map { it.id }

    /** Not found when there are no legs or the caller cannot view all of their portfolios. */
    fun viewableLegs(key: PayslipKey): List<Trn> {
        val legs =
            trnRepository
                .findByCallerRefProviderAndCallerRefBatch(PayslipLegs.PROVIDER, key.batch)
                .filter { PayslipKey.of(it) == key }
        if (legs.isEmpty() || !portfolios(legs).all(accessControl::canView)) {
            throw NotFoundException(NOT_FOUND)
        }
        return legs
    }

    fun writableLegs(key: PayslipKey): List<Trn> {
        val legs = viewableLegs(key)
        if (!portfolios(legs).all(accessControl::canWrite)) {
            throw ForbiddenException("You cannot change this payslip")
        }
        return legs
    }

    /** Legs normally share one portfolio; a position move can split them. Checked once each. */
    private fun portfolios(legs: List<Trn>): List<Portfolio> = legs.map { it.portfolio }.distinctBy { it.id }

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