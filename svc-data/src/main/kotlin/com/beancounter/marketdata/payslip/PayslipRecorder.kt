package com.beancounter.marketdata.payslip

import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.CpfSource
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.trn.TrnService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Records the transactions svc-retire calculated for a due payslip, then moves the recurring
 * payslip on to its next pay date, in one transaction. A message for a stopped payslip, for a
 * pay date other than the next one, for another portfolio or whose first leg has no complete
 * callerRef is dropped. svc-retire calculated the CPF, so its legs are recorded as CALCULATED.
 * The salary leg is recorded as a DEPOSIT, also when an older svc-retire sends it as INCOME.
 * Every leg is recorded as PROPOSED, whatever status the message carries: a scheduled payslip
 * waits for its owner to accept it ([PayslipSettlement.settle]). A PROPOSED payslip is a payslip
 * for its pay date like any other.
 * When the owner already has a payslip for the pay date, recorded by this row or entered by
 * hand, nothing is saved, but the row still advances: to the next pay date the owner has no
 * payslip for.
 */
@Service
@Transactional
class PayslipRecorder(
    private val recurringPayslipRepository: RecurringPayslipRepository,
    private val portfolioRepository: PortfolioRepository,
    private val trnService: TrnService,
    private val payslipCalendar: PayslipCalendar
) {
    /** Returns the transactions saved; empty when the message was dropped or already recorded. */
    fun record(payslipTrns: PayslipTrns): Collection<Trn> {
        val payslip = recurringPayslipRepository.findById(payslipTrns.recurringPayslipId).orElse(null)
        val portfolio = payslip?.let { portfolioRepository.findById(it.portfolioId).orElse(null) }
        val dropped =
            when {
                payslip == null || portfolio == null -> {
                    "no longer exists"
                }
                payslipTrns.payDate != payslip.nextPayDate -> {
                    "pay date ${payslipTrns.payDate} is not the next one (${payslip.nextPayDate})"
                }
                payslipTrns.portfolioId != payslip.portfolioId -> {
                    "transactions for portfolio ${payslipTrns.portfolioId}, scheduled for ${payslip.portfolioId}"
                }
                payslipTrns.trns.isEmpty() -> {
                    "no transactions for ${payslipTrns.payDate}"
                }
                !complete(payslipTrns.trns.first().callerRef) -> {
                    "first leg has no complete caller reference, so a redelivery could not be detected"
                }
                else -> {
                    return saveAndAdvance(payslip, portfolio, payslipTrns.trns)
                }
            }
        log.warn("Recurring payslip {}: {}, dropped", payslipTrns.recurringPayslipId, dropped)
        return emptyList()
    }

    private fun saveAndAdvance(
        payslip: RecurringPayslip,
        portfolio: Portfolio,
        trns: List<TrnInput>
    ): Collection<Trn> {
        val saved =
            if (payslipCalendar.recorded(payslip.ownerId, payslip.nextPayDate)) {
                log.info("Recurring payslip {}: {} already recorded", payslip.id, payslip.nextPayDate)
                emptyList()
            } else {
                trnService.save(
                    portfolio,
                    TrnRequest(
                        portfolio.id,
                        PayslipLegs
                            .withCpfSource(withSalaryDeposit(payslip.nextPayDate, trns), CpfSource.CALCULATED)
                            .map { it.copy(status = TrnStatus.PROPOSED) }
                    )
                )
            }
        recurringPayslipRepository.save(
            payslip.copy(
                nextPayDate =
                    payslipCalendar.nextOpen(
                        payslip.ownerId,
                        payslip.dayOfMonth,
                        PayDates.next(payslip.nextPayDate, payslip.dayOfMonth)
                    )
            )
        )
        return saved
    }

    /**
     * [trns] with a salary leg sent as INCOME recorded as the DEPOSIT it is now. A svc-retire
     * deployed before salary became a deposit still sends INCOME; the amount fields are the same.
     */
    private fun withSalaryDeposit(
        payDate: LocalDate,
        trns: List<TrnInput>
    ): List<TrnInput> {
        val salary = PayslipLegs.callerId(payDate, PayslipLegs.SALARY)
        return trns.map {
            if (it.callerRef.callerId == salary && it.trnType == TrnType.INCOME) {
                it.copy(trnType = TrnType.DEPOSIT)
            } else {
                it
            }
        }
    }

    /** The duplicate check needs a batch and a callerId; a blank one would be filled with a random id. */
    private fun complete(callerRef: CallerRef): Boolean =
        callerRef.batch.isNotBlank() && callerRef.callerId.isNotBlank()

    companion object {
        private val log = LoggerFactory.getLogger(PayslipRecorder::class.java)
    }
}