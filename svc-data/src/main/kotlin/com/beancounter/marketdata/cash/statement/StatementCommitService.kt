package com.beancounter.marketdata.cash.statement

import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.payslip.PayslipAccess
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.RecordedUploads
import com.beancounter.marketdata.trn.TrnService
import com.beancounter.marketdata.trn.settlement.cashLegInput
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Records the lines a user confirmed from a previewed bank account statement: each settles the
 * entry it was matched to, or is posted on its own date. All or nothing: a refused line undoes
 * the ones before it.
 */
@Service
@Transactional
class StatementCommitService(
    private val payslipAccess: PayslipAccess,
    private val systemUserService: SystemUserService,
    private val recordedUploads: RecordedUploads,
    private val trnService: TrnService,
    private val statementSettlement: StatementSettlement
) {
    fun commit(confirmed: ConfirmedStatement): StatementCommit {
        val portfolio = payslipAccess.writablePortfolio(confirmed.portfolioId)
        val currency = payslipAccess.accountCurrency(portfolio, confirmed.cashAssetId)
        StatementRules.checkCurrency(confirmed.currency, currency)
        val lines = confirmed.lines
        StatementRules.check(lines.map { it.id }, lines.map { it.amount })
        val closing = StatementRules.closingDate(confirmed.closingDate, lines.map { it.date })
        StatementRules.checkPast(lines.map { it.date } + closing)
        if (confirmed.uploadId.isBlank()) throw BusinessException("The statement needs an upload id")
        val owner = systemUserService.getOrThrow()
        recordedUploads.refuseRecorded(PROVIDER, confirmed.uploadId, owner)

        val (posts, settles) = lines.partition { it.payslip == null && it.trnId == null }
        val settled = statementSettlement.settle(portfolio, confirmed.cashAssetId, settles)

        /*
         * Money in is a DEPOSIT and money out a WITHDRAWAL, whatever it was for: neither is swept to
         * a funding portfolio, so the account holds what the bank says it does.
         */
        fun post(
            id: String,
            moved: BigDecimal,
            date: LocalDate,
            description: String?
        ) = cashLegInput(
            cashAssetId = confirmed.cashAssetId,
            trnType = if (moved.signum() > 0) TrnType.DEPOSIT else TrnType.WITHDRAWAL,
            amount = moved.abs(),
            currency = currency,
            tradeDate = date,
            status = TrnStatus.SETTLED,
            comments = description,
            callerRef = CallerRef(PROVIDER, confirmed.uploadId, RecordedUploads.recordedBy(owner) + id)
        ).copy(quantity = moved.abs(), cashAmount = moved)
        val adjustment =
            confirmed.adjustment
                ?.takeIf { it.signum() != 0 }
                ?.let { post(ADJUSTMENT_ID, it, closing, "Adjustment to statement balance") }
        val inputs = posts.map { post(LINE_ID + it.id, it.moved, it.date, it.description) } + listOfNotNull(adjustment)
        return StatementCommit(posted = posted(portfolio, inputs), settled = settled)
    }

    private fun posted(
        portfolio: Portfolio,
        inputs: List<TrnInput>
    ): List<String> {
        if (inputs.isEmpty()) return emptyList()
        return trnService.saveWithResult(portfolio, TrnRequest(portfolio.id, inputs)).trns.map { it.id }
    }

    companion object {
        /** The caller reference provider of every transaction posted from a bank account statement. */
        const val PROVIDER = "BANK"

        private const val LINE_ID = "line-"
        private const val ADJUSTMENT_ID = "adjustment"
    }
}