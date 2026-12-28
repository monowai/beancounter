package com.beancounter.marketdata.cash.statement

import com.beancounter.common.model.TrnStatus
import com.beancounter.marketdata.cash.ladder.AccountLedger
import com.beancounter.marketdata.payslip.PayslipAccess
import com.beancounter.marketdata.trn.TrnRepository
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

/** Previews what recording a bank account statement would do to a cash account. Writes nothing. */
@Service
@Transactional
class AccountStatementService(
    private val payslipAccess: PayslipAccess,
    private val trnRepository: TrnRepository,
    private val recordedEntries: RecordedEntries
) {
    fun preview(shown: ShownStatement): StatementPreview {
        val portfolio = payslipAccess.writablePortfolio(shown.portfolioId)
        StatementRules.checkCurrency(shown.currency, payslipAccess.accountCurrency(portfolio, shown.cashAssetId))
        StatementRules.check(shown.lines.map { it.id }, shown.lines.map { it.amount })
        val closing = StatementRules.closingDate(shown.closingDate, shown.lines.map { it.date })
        StatementRules.checkPast(shown.lines.map { it.date } + closing)
        // An entry can sit a few days after the line it is, so past the closing date too.
        val until = closing.plusDays(StatementMatcher.WINDOW_DAYS)
        val replaced =
            recordedEntries.postedLines(shown.replacedUploadIds, portfolio, shown.cashAssetId).map { it.id }.toSet()
        val (settled, proposed) =
            listOf(TrnStatus.SETTLED, TrnStatus.PROPOSED).map { status ->
                trnRepository
                    .findByPortfolioIdAndCashAssetId(portfolio.id, shown.cashAssetId, until, status)
                    .filter { it.id !in replaced }
            }
        val matched = StatementMatcher.match(shown.lines, AccountEntry.of(shown.cashAssetId, settled + proposed))
        val (recorded, unrecorded) = matched.partition { it.match == LineMatch.RECORDED }
        val counted = recorded.flatMap { it.entries }.flatMap { it.trns }.toSet()
        val ledger =
            AccountLedger(
                shown.cashAssetId,
                settled.filter { AccountEntry.postedOn(it) <= closing || it in counted }
            )
        val added = unrecorded.map { it.line }.filter { ledger.moves(it.date) }
        return StatementPreview(
            lines = matched.map { LinePreview(it.line.id, it.match, it.entries.map(AccountEntry::candidate)) },
            balance =
                StatementBalance(
                    recorded = ledger.balance,
                    after = ledger.balance + added.sumOf { signed(it.amount, it.credit) },
                    closing = shown.closingBalance
                )
        )
    }
}