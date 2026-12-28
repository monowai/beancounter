package com.beancounter.marketdata.cash.statement

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.payslip.PayslipKey
import com.beancounter.marketdata.payslip.PayslipResponse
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
    fun settle(
        portfolio: Portfolio,
        cashAssetId: String,
        lines: List<ConfirmedLine>
    ): SettledEntries {
        val payslips =
            lines.mapNotNull { line -> line.payslip?.let { settlePayslip(portfolio, cashAssetId, line, it) } }
        val trns = settleTrns(portfolio, cashAssetId, lines.filter { it.payslip == null })
        return SettledEntries(
            ids = payslips.flatMap { it.data.trnIds } + trns.ids,
            warnings = payslips.flatMap { it.warnings } + trns.warnings
        )
    }

    /** An amend with the payslip's own figures: it settles every leg, CPF too, on the new date. */
    private fun settlePayslip(
        portfolio: Portfolio,
        cashAssetId: String,
        line: ConfirmedLine,
        ref: PayslipRef
    ): PayslipResponse {
        val key = PayslipKey(ref.batch, ref.payDate)
        val payslip = payslipService.find(key)
        val waitsHere =
            payslip.status == TrnStatus.PROPOSED &&
                payslip.portfolioId == portfolio.id &&
                payslip.cashAssetId == cashAssetId
        if (!waitsHere || payslip.netPay.compareTo(line.moved) != 0) throw refused(line)
        // The amend records every leg in the salary's portfolio, so it would undo a move of the CPF.
        if (trnRepository.findAllById(payslip.trnIds).any { it.portfolio.id != portfolio.id }) {
            throw BusinessException(
                "The payslip for statement line ${line.id} is split between portfolios: accept it in Payslips first"
            )
        }
        return payslipService.amend(key, payslip.requestOn(line.date))
    }

    private fun settleTrns(
        portfolio: Portfolio,
        cashAssetId: String,
        lines: List<ConfirmedLine>
    ): SettledEntries {
        if (lines.isEmpty()) return SettledEntries()
        val found =
            trnRepository
                .findAllById(lines.mapNotNull { it.trnId })
                .filter { it.portfolio.id == portfolio.id }
                .associateBy { it.id }
        val waiting = lines.map { it to waiting(found[it.trnId], cashAssetId, it) }
        val ids = waiting.map { (_, trn) -> trn.id }
        if (ids.distinct().size != ids.size) {
            throw BusinessException("Two statement lines cannot settle one transaction")
        }
        // A trade or a dividend keeps its own date, which its position is worked out from.
        waiting
            .filter { (_, trn) -> trn.trnType in DATED_BY_BANK }
            .forEach { (line, trn) -> trn.tradeDate = line.date }
        // One that cannot settle yet is left out of the answer, not refused.
        val settled = trnSettlementService.settleTransactions(portfolio.id, ids)
        if (settled.trns.size != ids.size) {
            throw BusinessException("A transaction the statement settles cannot settle yet")
        }
        return SettledEntries(ids, settled.warnings)
    }

    /** The transaction [found] for [line], when it still waits in the account for that amount. */
    private fun waiting(
        found: Trn?,
        cashAssetId: String,
        line: ConfirmedLine
    ): Trn = found?.takeIf { waits(it, cashAssetId, line) } ?: throw refused(line)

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

/** The [ids] of the transactions settled, and what their owner should know of the cash that moved. */
data class SettledEntries(
    val ids: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
)
