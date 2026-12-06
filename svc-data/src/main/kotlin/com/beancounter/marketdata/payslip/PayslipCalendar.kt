package com.beancounter.marketdata.payslip

import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Which pay dates an owner already has a payslip for, in any of their portfolios and whatever
 * recorded it. An owner has at most one payslip per pay date.
 */
@Service
class PayslipCalendar(
    private val trnRepository: TrnRepository
) {
    fun recorded(
        ownerId: String,
        payDate: LocalDate
    ): Boolean =
        trnRepository.existsByProviderOwnerAndCallerIdPrefix(
            PayslipLegs.PROVIDER,
            ownerId,
            PayslipLegs.callerIdPrefix(payDate) + "%"
        )

    /** The first pay date on [dayOfMonth], on or after [from], that the owner has no payslip for. */
    fun nextOpen(
        ownerId: String,
        dayOfMonth: Int,
        from: LocalDate
    ): LocalDate =
        generateSequence(PayDates.onOrAfter(from, dayOfMonth)) { PayDates.next(it, dayOfMonth) }
            .first { !recorded(ownerId, it) }
}