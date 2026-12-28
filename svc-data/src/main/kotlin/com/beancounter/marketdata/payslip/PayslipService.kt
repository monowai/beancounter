package com.beancounter.marketdata.payslip

import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.cash.CashLegs
import com.beancounter.marketdata.trn.TrnChangeEffects
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.TrnService
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Payslips as one unit: the legs sharing callerRef `PAYSLIP / <batch> / <payDate>-N`. Access
 * and request checks are in [PayslipAccess]. Amend replaces every leg in one transaction and
 * keeps the batch and pay date; delete removes them. Both invalidate each affected portfolio
 * from its earliest affected trade date, and take back a salary that was swept to a funding
 * portfolio while salary was recorded as INCOME. An owner has one payslip per pay date; creating or
 * deleting one moves their recurring payslip to the next pay date they have none for. Settling
 * a PROPOSED payslip is in [PayslipSettlement].
 */
@Service
@Transactional
class PayslipService(
    private val trnRepository: TrnRepository,
    private val trnService: TrnService,
    private val trnChangeEffects: TrnChangeEffects,
    private val payslipAccess: PayslipAccess,
    private val recurringPayslipService: RecurringPayslipService,
    private val entityManager: EntityManager
) {
    private val keyGenUtils = KeyGenUtils()

    /** The payslips in the caller's portfolios, newest trade date first. */
    fun list(): List<Payslip> {
        val portfolioIds = payslipAccess.viewablePortfolioIds()
        if (portfolioIds.isEmpty()) return emptyList()
        return trnRepository
            .findByCallerRefProviderAndPortfolioIdIn(PayslipLegs.PROVIDER, portfolioIds)
            .groupBy { PayslipKey.of(it) }
            .mapNotNull { (key, legs) -> key?.let { PayslipLegs.toPayslip(it.batch, it.payDate, legs) } }
            .sortedWith(compareByDescending<Payslip> { it.tradeDate }.thenByDescending { it.payDate })
    }

    fun find(key: PayslipKey): Payslip = payslip(key, payslipAccess.viewableLegs(key))

    /**
     * Records a new payslip under a new batch; its pay date is the trade date. Refused
     * (400) when the portfolio's owner already has a payslip for that date.
     */
    fun create(request: PayslipRequest): Payslip {
        val portfolio = payslipAccess.writablePortfolio(request.portfolioId)
        payslipAccess.requireNewPayDate(portfolio, request.tradeDate)
        val key = PayslipKey(keyGenUtils.id, request.tradeDate)
        val created = payslip(key, save(portfolio, key, request, payslipAccess.currency(portfolio, request)))
        recurringPayslipService.resync(portfolio.owner.id)
        return created
    }

    /**
     * Replaces every leg of the payslip with legs built from [request], under the same batch and
     * pay date. The old legs are deleted and flushed first: callerRef is unique.
     */
    fun amend(
        key: PayslipKey,
        request: PayslipRequest
    ): PayslipResponse {
        val old = payslipAccess.writableLegs(key)
        val portfolio = payslipAccess.writablePortfolio(request.portfolioId)
        val currency = payslipAccess.currency(portfolio, request)
        val swept = unsweep(key, old)
        trnRepository.deleteAll(old)
        entityManager.flush()
        val legs = save(portfolio, key, request, currency)
        // The save invalidates the new portfolio from the new trade date; the old legs may sit
        // earlier or in another portfolio.
        invalidate(old + swept.legs) { portfolioId, fromDate ->
            portfolioId != portfolio.id || fromDate < request.tradeDate
        }
        return PayslipResponse(payslip(key, legs), swept.warnings)
    }

    /** Deletes every leg of the payslip. Returns the deleted trn ids. */
    fun delete(key: PayslipKey): List<String> {
        val legs = payslipAccess.writableLegs(key)
        val swept = unsweep(key, legs)
        trnRepository.deleteAll(legs)
        invalidate(legs + swept.legs) { _, _ -> true }
        recurringPayslipService.resync(
            legs
                .first()
                .portfolio.owner.id
        )
        return legs.map { it.id }
    }

    /**
     * Deletes the auto-settle legs of the salary leg in [legs] and returns them. A salary
     * recorded as INCOME was swept to the funding portfolio; as a DEPOSIT it is not, so nothing
     * else would remove the pair.
     */
    private fun unsweep(
        key: PayslipKey,
        legs: Collection<Trn>
    ): CashLegs {
        val salary = PayslipLegs.callerId(key.payDate, PayslipLegs.SALARY)
        return legs
            .singleOrNull { it.callerRef?.callerId == salary }
            ?.let(trnChangeEffects::dropCashLegs)
            ?: CashLegs()
    }

    private fun save(
        portfolio: Portfolio,
        key: PayslipKey,
        request: PayslipRequest,
        currency: String
    ): Collection<Trn> {
        val inputs = PayslipLegs.build(key.batch, key.payDate, request, currency)
        return trnService.saveWithResult(portfolio, TrnRequest(portfolio.id, inputs)).trns
    }

    private fun invalidate(
        legs: Collection<Trn>,
        needed: (String, LocalDate) -> Boolean
    ) {
        legs
            .groupBy { it.portfolio.id }
            .mapValues { (_, trns) -> trns.minOf { it.tradeDate } }
            .filter { (portfolioId, fromDate) -> needed(portfolioId, fromDate) }
            .forEach { (portfolioId, fromDate) -> trnChangeEffects.invalidate(portfolioId, fromDate) }
    }

    private fun payslip(
        key: PayslipKey,
        legs: Collection<Trn>
    ): Payslip =
        PayslipLegs.toPayslip(key.batch, key.payDate, legs)
            ?: throw NotFoundException(PayslipAccess.NOT_FOUND)
}