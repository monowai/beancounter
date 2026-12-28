package com.beancounter.marketdata.cash.statement

import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.TrnType
import java.math.BigDecimal
import java.time.LocalDate

/**
 * POST /cash/statements/preview body: the lines a bank account statement shows, to be matched
 * against what the cash account [cashAssetId] holds in the portfolio. Nothing is recorded.
 */
data class ShownStatement(
    val portfolioId: String,
    val cashAssetId: String,
    /** The statement's currency, which must be the account's. */
    val currency: String,
    val lines: List<ShownLine>,
    val closingBalance: BigDecimal? = null,
    /** The statement's last day; the latest line's date when none is given. */
    val closingDate: LocalDate? = null,
    /** The uploads whose posted lines the statement's balance is to replace: the account is read without them. */
    val replacedUploadIds: List<String> = emptyList()
)

/**
 * @property id the caller's own, unique in the statement
 * @property amount what moved, never negative
 * @property credit true for money into the account
 * @property salary true for pay, which may be a waiting payslip whose net was estimated
 */
data class ShownLine(
    val id: String,
    val date: LocalDate,
    val amount: BigDecimal,
    val credit: Boolean = false,
    val salary: Boolean = false
)

data class StatementPreviewResponse(
    val data: StatementPreview
)

data class StatementPreview(
    val lines: List<LinePreview>,
    val balance: StatementBalance
)

/** What recording a line would do, and the entries of the account it was matched to. */
data class LinePreview(
    val id: String,
    val match: LineMatch,
    val candidates: List<LineCandidate> = emptyList()
)

enum class LineMatch {
    /** Nothing in the account fits: the line would be posted. */
    NEW,

    /** One proposed entry fits: it would settle, on the line's date unless it is a trade or a dividend. */
    SETTLES,

    /** The account already holds it, settled: there is nothing to record. */
    RECORDED,

    /** Several entries fit equally: the user picks one, or posts the line. */
    CHOOSE,

    /** Pay near a waiting payslip whose net differs: the user corrects the payslip first. */
    CHECK
}

/** An entry a line may be: a payslip, as one entry of its net pay, or a transaction. */
data class LineCandidate(
    val payslip: PayslipRef? = null,
    val trnId: String? = null,
    val date: LocalDate,
    val amount: BigDecimal,
    val settled: Boolean,
    val description: String? = null
)

data class PayslipRef(
    val batch: String,
    val payDate: LocalDate
)

/**
 * @property recorded the account's settled balance on the closing date, with any later entry that
 * is one of the statement's lines
 * @property after that balance once every line not yet recorded is
 * @property closing the statement's closing balance, when printed
 */
data class StatementBalance(
    val recorded: BigDecimal,
    val after: BigDecimal,
    val closing: BigDecimal? = null
) {
    /** What is missing to reach [closing]; null when none is printed. */
    val gap: BigDecimal?
        get() = closing?.subtract(after)
}

/**
 * POST /cash/statements/commit body: the lines the user confirmed. [uploadId] is the caller's own
 * for one read of a statement, and is recorded once. [adjustment] is posted on [closingDate] and
 * only when the user asked for it: a positive one adds to the balance.
 */
data class ConfirmedStatement(
    val portfolioId: String,
    val cashAssetId: String,
    val currency: String,
    val uploadId: String,
    val lines: List<ConfirmedLine> = emptyList(),
    val adjustment: BigDecimal? = null,
    val closingDate: LocalDate? = null
)

/** One confirmed line: settles [payslip], else [trnId], else is posted. */
data class ConfirmedLine(
    val id: String,
    val date: LocalDate,
    val amount: BigDecimal,
    val credit: Boolean = false,
    val description: String? = null,
    val payslip: PayslipRef? = null,
    val trnId: String? = null
) {
    /** What the line adds to the account's balance. */
    val moved: BigDecimal
        get() = signed(amount, credit)
}

data class StatementCommitResponse(
    val data: StatementCommit
)

/**
 * The ids of the transactions posted, and of those settled. [warnings] say what settling did to the
 * owner's cash that they should check.
 */
data class StatementCommit(
    val posted: List<String>,
    val settled: List<String>,
    val warnings: List<String> = emptyList()
)

/**
 * PUT /cash/statements/{statementId} body: what the statement keeps in its account in place of its lines.
 *
 * @property closingBalance what the account holds at the end of [closingDate]; negative when overdrawn
 * @property expenses what the statement spent, a net refund negative; no entry when none or zero
 * @property uploadIds the uploads that posted this statement's lines, which go
 */
data class StatementClosing(
    val portfolioId: String,
    val cashAssetId: String,
    val currency: String,
    val closingDate: LocalDate,
    val closingBalance: BigDecimal,
    val expenses: BigDecimal? = null,
    val uploadIds: List<String> = emptyList()
)

data class StatementEntriesResponse(
    val data: StatementEntries
)

/**
 * @property kept the ids of the entries a statement has now
 * @property removed how many posted lines its new entries took the place of, or how many entries of its own went
 */
data class StatementEntries(
    val kept: List<String> = emptyList(),
    val removed: Int
)

internal fun signed(
    amount: BigDecimal,
    credit: Boolean
): BigDecimal = if (credit) amount else amount.negate()

/**
 * [entry] as money [moved] in the account, in when positive. It is a DEPOSIT or a WITHDRAWAL whatever it was
 * for: neither is swept to a funding portfolio, so the account holds what the bank says it does.
 */
internal fun accountMovement(
    entry: TrnInput,
    moved: BigDecimal
): TrnInput =
    entry.copy(
        trnType = if (moved.signum() > 0) TrnType.DEPOSIT else TrnType.WITHDRAWAL,
        quantity = moved.abs(),
        cashAmount = moved
    )