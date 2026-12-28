package com.beancounter.marketdata.payslip

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.TrnStatus
import com.beancounter.marketdata.trn.settlement.TrnSettlementService
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

/**
 * Accepts a PROPOSED payslip: every leg settles in one transaction through
 * [TrnSettlementService], so cash and cache invalidation follow the same rules as any other
 * settled transaction. The caller needs write access to the payslip ([PayslipAccess]).
 */
@Service
@Transactional
class PayslipSettlement(
    private val payslipAccess: PayslipAccess,
    private val trnSettlementService: TrnSettlementService
) {
    /**
     * Settles every PROPOSED leg of the payslip, each portfolio's legs through
     * [TrnSettlementService.settleTransactions]: a position move can leave the cash legs and
     * the CPF leg in different portfolios. An already settled payslip is returned as it is.
     * Refused (400) when a leg cannot settle yet: the exception rolls back this transaction,
     * so the legs already settled return to PROPOSED. The check reads `proposed` after the loop,
     * which holds because one persistence context returns the same instances settle flips.
     */
    fun settle(key: PayslipKey): PayslipResponse {
        val legs = payslipAccess.writableLegs(key)
        val proposed = legs.filter { it.status == TrnStatus.PROPOSED }
        val warnings =
            proposed
                .groupBy({ it.portfolio.id }, { it.id })
                .flatMap { (portfolioId, trnIds) ->
                    trnSettlementService.settleTransactions(portfolioId, trnIds).warnings
                }
        if (proposed.any { it.status == TrnStatus.PROPOSED }) {
            throw BusinessException("This payslip cannot be settled yet")
        }
        val payslip =
            PayslipLegs.toPayslip(key.batch, key.payDate, legs)
                ?: throw NotFoundException(PayslipAccess.NOT_FOUND)
        return PayslipResponse(payslip, warnings)
    }
}