package com.beancounter.marketdata.cash.statement

import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.payslip.PayslipAccess
import com.beancounter.marketdata.trn.TrnService
import com.beancounter.marketdata.trn.settlement.cashLegInput
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Keeps the two entries a bank statement has in its cash account when its lines are not posted: the
 * closing balance, and one expenses entry for what it spent (bc-domain SPEND_STATEMENT.md, Closing
 * balance only). Their caller reference is [PROVIDER] / the statement's id, so a client can open the
 * statement from either. All or nothing.
 */
@Service
@Transactional
class StatementEntriesService(
    private val payslipAccess: PayslipAccess,
    private val recordedEntries: RecordedEntries,
    private val accountHolders: AccountHolders,
    private val trnService: TrnService,
    private val keyGenUtils: KeyGenUtils
) {
    /**
     * Sets the entries of [statementId] to [closing], in place of any it has, and of the lines its
     * uploads posted. What those uploads settled, such as a payslip, stays.
     */
    fun set(
        statementId: String,
        closing: StatementClosing
    ): StatementEntries {
        val portfolio = payslipAccess.writablePortfolio(closing.portfolioId)
        val currency = payslipAccess.accountCurrency(portfolio, closing.cashAssetId)
        StatementRules.checkCurrency(closing.currency, currency)
        StatementRules.checkPast(listOf(closing.closingDate))
        accountHolders.requireOnly(portfolio, closing.cashAssetId)
        val posted = recordedEntries.postedLines(closing.uploadIds, portfolio, closing.cashAssetId)
        recordedEntries.delete(own(statementId) + posted)
        val saved =
            trnService.saveWithResult(portfolio, TrnRequest(portfolio.id, inputs(statementId, closing, currency))).trns
        return StatementEntries(saved.map { it.id }, posted.size)
    }

    /** Removes the entries of [statementId]; none when it has none. */
    fun remove(statementId: String): StatementEntries {
        val own = own(statementId)
        recordedEntries.delete(own)
        return StatementEntries(removed = own.size)
    }

    private fun inputs(
        statementId: String,
        closing: StatementClosing,
        currency: String
    ): List<TrnInput> {
        fun entry(
            type: TrnType,
            amount: BigDecimal,
            comments: String
        ) = cashLegInput(
            cashAssetId = closing.cashAssetId,
            trnType = type,
            amount = amount,
            currency = currency,
            tradeDate = closing.closingDate,
            status = TrnStatus.SETTLED,
            comments = comments,
            callerRef = CallerRef(PROVIDER, statementId, recordedEntries.recordedBy() + keyGenUtils.id)
        )
        val expenses =
            closing.expenses?.takeIf { it.signum() != 0 }?.let {
                accountMovement(entry(TrnType.WITHDRAWAL, it.abs(), "Statement expenses"), it.negate())
            }
        val balance =
            entry(
                TrnType.BALANCE,
                closing.closingBalance,
                "Statement closing balance"
            ).copy(quantity = closing.closingBalance)
        return listOfNotNull(expenses, balance)
    }

    private fun own(statementId: String): List<Trn> = recordedEntries.of(PROVIDER, statementId)

    companion object {
        /** The caller reference provider of a statement's own entries; the batch is svc-retire's statement id. */
        const val PROVIDER = "STATEMENT"
    }
}