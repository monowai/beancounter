package com.beancounter.marketdata.payslip

import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CpfSource
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.utils.DateUtils
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

/**
 * PUT /payslips/recurring body: paid on [dayOfMonth], or on the month's last day when the
 * month is shorter. The next pay date is worked out, never sent.
 */
data class RecurringPayslipRequest(
    val portfolioId: String,
    val cashAssetId: String,
    val grossSalary: BigDecimal,
    val tax: BigDecimal = BigDecimal.ZERO,
    val dayOfMonth: Int
)

/** The caller's recurring payslip; [data] is null when there is none. */
data class RecurringPayslipResponse(
    val data: RecurringPayslip?
)

/**
 * POST /payslips and PUT /payslips/{batch}/{payDate} body: one payslip, recorded as up to four
 * legs in the cash asset's currency. [employeeContribution], [buckets] and [cpfSource] apply only
 * with a [cpfAssetId]. Only a caller that sends CALCULATED (svc-retire) is recorded as calculated;
 * an absent [cpfSource] is recorded as KEYED.
 */
data class PayslipRequest(
    val portfolioId: String,
    val cashAssetId: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = DateUtils.FORMAT)
    val tradeDate: LocalDate,
    val grossSalary: BigDecimal,
    val tax: BigDecimal = BigDecimal.ZERO,
    val cpfAssetId: String? = null,
    val employeeContribution: BigDecimal = BigDecimal.ZERO,
    val buckets: Map<String, BigDecimal> = emptyMap(),
    val cpfSource: CpfSource? = null
)

/**
 * One payslip, derived from its stored legs. Keyed by [batch] and [payDate]; [payDate] stays put
 * when an amend moves [tradeDate]. [netPay] is what reached cash: gross less the employee
 * contribution and tax. [cpfSource] is NONE when the payslip carries no CPF. [status] is
 * PROPOSED while any leg waits for the owner to accept it, otherwise SETTLED.
 */
data class Payslip(
    val batch: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = DateUtils.FORMAT)
    val payDate: LocalDate,
    val portfolioId: String,
    val portfolioCode: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = DateUtils.FORMAT)
    val tradeDate: LocalDate,
    val cashAssetId: String,
    val cashAssetName: String,
    val currency: String,
    val grossSalary: BigDecimal,
    val tax: BigDecimal,
    val employeeContribution: BigDecimal,
    val cpfAssetId: String?,
    val cpfContribution: BigDecimal,
    val buckets: Map<String, BigDecimal>,
    val netPay: BigDecimal,
    val trnIds: List<String>,
    val cpfSource: CpfSource,
    val status: TrnStatus
) {
    /** The request that records this payslip again with its own figures, on [date]. */
    fun requestOn(date: LocalDate) =
        PayslipRequest(
            portfolioId = portfolioId,
            cashAssetId = cashAssetId,
            tradeDate = date,
            grossSalary = grossSalary,
            tax = tax,
            cpfAssetId = cpfAssetId,
            employeeContribution = employeeContribution,
            buckets = buckets,
            cpfSource = cpfSource
        )
}

/** [warnings] say what the write did to the owner's cash that they should check. */
data class PayslipResponse(
    val data: Payslip,
    val warnings: List<String> = emptyList()
)

/** The caller's payslips, newest trade date first. */
data class PayslipsResponse(
    val data: List<Payslip>
)

/** The ids of the deleted legs. */
data class PayslipDeleteResponse(
    val data: List<String>
)

/*
 * Messages exchanged with svc-retire. svc-retire consumes beancounter jars at a released
 * version, so neither side shares a class: each declares its own, matching the agreed JSON
 * (see PayslipContractTest for the sample documents).
 */

/** svc-data -> svc-retire on `payslipDue-out-0`: a recurring payslip whose pay date has arrived. */
data class PayslipDue(
    val recurringPayslipId: String,
    // SystemUser.id
    val ownerId: String,
    val portfolioId: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = DateUtils.FORMAT)
    val payDate: LocalDate,
    val grossSalary: BigDecimal,
    val tax: BigDecimal,
    // The cash asset's currency
    val currency: String,
    val cashAssetId: String,
    val cpfAssetId: String? = null,
    val yearOfBirth: Int? = null,
    val monthOfBirth: Int? = null
)

/** svc-retire -> svc-data on `payslipTrnConsumer-in-0`: the transactions for one payslip. */
data class PayslipTrns(
    val recurringPayslipId: String,
    val portfolioId: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = DateUtils.FORMAT)
    val payDate: LocalDate,
    val trns: List<TrnInput> = emptyList()
)