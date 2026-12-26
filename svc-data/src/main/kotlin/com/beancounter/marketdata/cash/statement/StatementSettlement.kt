package com.beancounter.marketdata.cash.statement

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.payslip.PayslipKey
import com.beancounter.marketdata.payslip.PayslipService
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.settlement.TrnSettlementService
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

/**
 * Settles the proposed entries statement lines were matched to, on each line's date; a trade or a
 * dividend keeps its own. Each entry is checked again here: it must still wait in this account and
 * come to exactly the line's amount.
 */
@Service
@Transactional
class StatementSettlement(
    private val payslipService: PayslipService,
    private val trnRepository: TrnRepository,
    private val trnSettlementService: TrnSettlementService
) {
    /** Returns the ids of the transactions settled. */
    fun settle(
        portfolio: Portfolio,
        cashAssetId: String,
        lines: List<ConfirmedLine>
    ): List<String> {
        val payslips =
            lines.flatMap { line -> line.payslip?.let { settlePayslip(portfolio, cashAssetId, line, it) }.orEmpty() }
        return payslips + settleTrns(portfolio, cashAssetId, lines.filter { it.payslip == null })
    }

    /** An amend with the payslip's own figures: it settles every leg, CPF too, on the new date. */
    private fun settlePayslip(
        portfolio: Portfolio,
        cashAssetId: String,
        line: ConfirmedLine,
        ref: PayslipRef
    ): List<String> {
        val key = PayslipKey(ref.batch, ref.payDate)
        val payslip = payslipService.find(key)
        val waitsHere =
            payslip.status == TrnStatus.PROPOSED &&
                payslip.portfolioId == portfolio.id &&
                payslip.cashAssetId == cashAssetId
        if (!waitsHere || payslip.netPay.compareTo(line.moved) != 0) throw refused(line)
        return payslipService.amend(key, payslip.requestOn(line.date)).trnIds
    }

    private fun settleTrns(
        portfolio: Portfolio,
        cashAssetId: String,
        lines: List<ConfirmedLine>
    ): List<String> {
        if (lines.isEmpty()) return emptyList()
        val found =
            trnRepository
                .findAllById(lines.mapNotNull { it.trnId })
                .filter { it.portfolio.id == portfolio.id }
                .associateBy { it.id }
        val ids = lines.map { waiting(found[it.trnId], cashAssetId, it).id }
        if (ids.distinct().size != ids.size) {
            throw BusinessException("Two statement lines cannot settle one transaction")
        }
        // One that cannot settle yet is left out of the answer, not refused.
        if (trnSettlementService.settleTransactions(portfolio.id, ids).size != ids.size) {
            throw BusinessException("A transaction the statement settles cannot settle yet")
        }
        return ids
    }

    /** The transaction [found] for [line], moved to the line's date where the bank's date is its date. */
    private fun waiting(
        found: Trn?,
        cashAssetId: String,
        line: ConfirmedLine
    ): Trn {
        val trn = found?.takeIf { waits(it, cashAssetId, line) } ?: throw refused(line)
        // A trade or a dividend keeps its own date, which its position is worked out from.
        if (trn.trnType in DATED_BY_BANK) trn.tradeDate = line.date
        return trn
    }

    private fun waits(
        trn: Trn,
        cashAssetId: String,
        line: ConfirmedLine
    ): Boolean {
        val entry = AccountEntry.of(cashAssetId, listOf(trn)).singleOrNull() ?: return false
        return entry.payslip == null && !entry.settled && entry.moved.compareTo(line.moved) == 0
    }

    private fun refused(line: ConfirmedLine) =
        BusinessException("Statement line ${line.id} no longer matches what it was to settle")

    companion object {
        /** Money in or out alone, so the bank's date is its date. */
        private val DATED_BY_BANK =
            setOf(TrnType.DEPOSIT, TrnType.WITHDRAWAL, TrnType.DEDUCTION, TrnType.INCOME, TrnType.EXPENSE)
    }
}