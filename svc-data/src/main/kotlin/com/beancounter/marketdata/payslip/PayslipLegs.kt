package com.beancounter.marketdata.payslip

import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.CpfSource
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * The legs of one payslip, built here as SETTLED for every manual payslip and its amends.
 * svc-retire `PayslipCalculator` builds the same legs for recurring payslips, which
 * [PayslipRecorder] records as PROPOSED. Every leg carries callerRef
 * `PAYSLIP / <batch> / <payDate>-<leg>`:
 *  1. DEPOSIT the gross salary into cash. Salary is money paid in, not a return on the account,
 *     so it is not INCOME, and it stays in the portfolio and account the payslip names: a
 *     DEPOSIT is never swept to a funding portfolio.
 *  2. DEDUCTION the employee CPF contribution from cash (CPF asset, employee > 0).
 *  3. DEDUCTION the tax from cash (tax > 0; `tax` carries the amount).
 *  4. ADD the bucket total to the CPF asset, no cash impact, with `subAccounts` (CPF asset, buckets).
 * Money is rounded half-up to 2 dp. The CPF legs (2 and 4) carry `cpfSource`: CALCULATED only
 * when the caller says so, otherwise KEYED. A CPF leg without one predates the field: KEYED.
 */
object PayslipLegs {
    const val PROVIDER = "PAYSLIP"
    const val SALARY = 1
    const val EMPLOYEE_CPF = 2
    const val TAX = 3
    const val CPF_CREDIT = 4

    fun build(
        batch: String,
        payDate: LocalDate,
        request: PayslipRequest,
        currency: String
    ): List<TrnInput> {
        val legs = Legs(batch, payDate, request, currency)
        val cpfAssetId = request.cpfAssetId
        val legList =
            buildList {
                add(legs.cash(SALARY, TrnType.DEPOSIT, money(request.grossSalary), "Salary"))
                if (cpfAssetId != null && request.employeeContribution.signum() > 0) {
                    add(
                        legs.cash(
                            EMPLOYEE_CPF,
                            TrnType.DEDUCTION,
                            money(request.employeeContribution),
                            "Employee CPF contribution"
                        )
                    )
                }
                if (request.tax.signum() > 0) {
                    add(legs.cash(TAX, TrnType.DEDUCTION, money(request.tax), "Tax"))
                }
                if (cpfAssetId != null && request.buckets.isNotEmpty()) {
                    add(legs.cpfCredit(cpfAssetId))
                }
            }
        val cpfSource = if (request.cpfSource == CpfSource.CALCULATED) CpfSource.CALCULATED else CpfSource.KEYED
        return withCpfSource(legList, cpfSource)
    }

    /** [trns] with their CPF legs marked as [cpfSource]: a recurring payslip's are calculated. */
    fun withCpfSource(
        trns: List<TrnInput>,
        cpfSource: CpfSource
    ): List<TrnInput> = trns.map { if (leg(it.callerRef.callerId) in CPF_LEGS) it.copy(cpfSource = cpfSource) else it }

    fun callerId(
        payDate: LocalDate,
        leg: Int
    ) = "${callerIdPrefix(payDate)}$leg"

    /** What every leg's callerId on [payDate] starts with. */
    fun callerIdPrefix(payDate: LocalDate) = "$payDate-"

    /** The pay date prefix of a payslip callerId (`yyyy-MM-dd-N`), or null when it has none. */
    fun payDate(callerId: String): LocalDate? =
        runCatching { LocalDate.parse(callerId.substringBeforeLast('-')) }.getOrNull()

    private val CPF_LEGS = setOf(EMPLOYEE_CPF, CPF_CREDIT)

    private fun leg(callerId: String): Int? = callerId.substringAfterLast('-').toIntOrNull()

    private fun leg(trn: Trn): Int? = trn.callerRef?.let { leg(it.callerId) }

    /**
     * The payslip [legs] describe, or null when they hold no salary leg. Amounts are read
     * unsigned from each leg's trade amount.
     */
    fun toPayslip(
        batch: String,
        payDate: LocalDate,
        legs: Collection<Trn>
    ): Payslip? {
        val byLeg = legs.associateBy { leg(it) }
        val salary = byLeg[SALARY] ?: return null
        val gross = amount(byLeg[SALARY])
        val employee = amount(byLeg[EMPLOYEE_CPF])
        val tax = amount(byLeg[TAX])
        val cpf = byLeg[CPF_CREDIT]
        val cpfLeg = cpf ?: byLeg[EMPLOYEE_CPF]
        return Payslip(
            batch = batch,
            payDate = payDate,
            portfolioId = salary.portfolio.id,
            portfolioCode = salary.portfolio.code,
            tradeDate = salary.tradeDate,
            cashAssetId = salary.asset.id,
            cashAssetName = salary.asset.name ?: salary.asset.code,
            currency = salary.tradeCurrency.code,
            grossSalary = gross,
            tax = tax,
            employeeContribution = employee,
            cpfAssetId = cpf?.asset?.id,
            cpfContribution = amount(cpf),
            buckets = cpf?.subAccounts.orEmpty(),
            netPay = gross - employee - tax,
            trnIds = legs.map { it.id },
            cpfSource = cpfLeg?.let { it.cpfSource ?: CpfSource.KEYED } ?: CpfSource.NONE,
            status = if (legs.any { it.status == TrnStatus.PROPOSED }) TrnStatus.PROPOSED else TrnStatus.SETTLED
        )
    }

    private fun amount(trn: Trn?): BigDecimal = money(trn?.tradeAmount?.abs() ?: BigDecimal.ZERO)

    private fun money(amount: BigDecimal): BigDecimal = amount.setScale(2, RoundingMode.HALF_UP)

    private class Legs(
        private val batch: String,
        private val payDate: LocalDate,
        private val request: PayslipRequest,
        private val currency: String
    ) {
        /**
         * Cash legs follow the cash convention: price 1, the amount in quantity. A DEPOSIT credits
         * cash, a DEDUCTION debits it; the tax leg also carries the amount as `tax`.
         */
        fun cash(
            leg: Int,
            type: TrnType,
            amount: BigDecimal,
            comments: String
        ) = TrnInput(
            callerRef = callerRef(leg),
            assetId = request.cashAssetId,
            cashAssetId = request.cashAssetId,
            trnType = type,
            quantity = amount,
            price = BigDecimal.ONE,
            tradeCurrency = currency,
            cashCurrency = currency,
            tradeAmount = amount,
            cashAmount = if (TrnType.isCashCredited(type)) amount else amount.negate(),
            tradeDate = request.tradeDate,
            fees = BigDecimal.ZERO,
            tax = if (leg == TAX) amount else BigDecimal.ZERO,
            status = TrnStatus.SETTLED,
            comments = comments
        )

        /** ADD has no cash impact: no cash asset, cash amount 0, settlement currency nominal. */
        fun cpfCredit(cpfAssetId: String): TrnInput {
            val subAccounts = request.buckets.mapValues { money(it.value) }
            val total = money(subAccounts.values.fold(BigDecimal.ZERO, BigDecimal::add))
            return TrnInput(
                callerRef = callerRef(CPF_CREDIT),
                assetId = cpfAssetId,
                trnType = TrnType.ADD,
                quantity = total,
                price = BigDecimal.ONE,
                tradeCurrency = currency,
                cashCurrency = currency,
                tradeAmount = total,
                cashAmount = BigDecimal.ZERO,
                tradeDate = request.tradeDate,
                fees = BigDecimal.ZERO,
                tax = BigDecimal.ZERO,
                status = TrnStatus.SETTLED,
                comments = "CPF contribution",
                subAccounts = subAccounts
            )
        }

        private fun callerRef(leg: Int) = CallerRef(PROVIDER, batch, callerId(payDate, leg))
    }
}

/** A payslip's identity: its batch and the pay date prefix of its callerId. */
data class PayslipKey(
    val batch: String,
    val payDate: LocalDate
) {
    companion object {
        /** The key of a payslip leg, or null when its callerId has no pay date prefix. */
        fun of(trn: Trn): PayslipKey? {
            val callerRef = trn.callerRef ?: return null
            val payDate = PayslipLegs.payDate(callerRef.callerId) ?: return null
            return PayslipKey(callerRef.batch, payDate)
        }
    }
}