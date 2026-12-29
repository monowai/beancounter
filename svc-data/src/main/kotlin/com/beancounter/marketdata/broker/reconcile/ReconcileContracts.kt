package com.beancounter.marketdata.broker.reconcile

import com.beancounter.common.contracts.Payload
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.broker.GlobalBroker
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * What a brokerage statement shows, as read from a screenshot.
 *
 * @property portfolioId the portfolio the holdings would be recorded in; null for one the
 * user will create when recording
 * @property brokerId the caller's broker, when the user has already chosen it
 * @property globalBrokerId the firm the user chose for an account they will create when
 * recording: with no [brokerId], the preview uses this firm and matches no account
 * @property brokerName the firm's name as printed on the statement
 * @property accountNumber the visible digits of the account number, e.g. "482"
 * @property valueAsCost the user asked for a holding with no cost to be costed at what it is
 * worth: its value on the statement, else its price on [recordDate]
 * @property recordDate the date the holdings would be recorded on; today when absent
 */
data class ShownHoldings(
    val portfolioId: String? = null,
    val brokerId: String? = null,
    val globalBrokerId: String? = null,
    val brokerName: String? = null,
    val accountNumber: String? = null,
    val rows: List<ShownHolding> = emptyList(),
    val valueAsCost: Boolean = false,
    val recordDate: LocalDate? = null
)

/**
 * One holding on the statement. Only [code] is certain to be legible.
 *
 * @property costBasis the total cost of the holding
 * @property currency the ISO code of the money printed for it, when legible
 */
data class ShownHolding(
    val code: String,
    val market: String? = null,
    val quantity: BigDecimal? = null,
    val costBasis: BigDecimal? = null,
    val costPerShare: BigDecimal? = null,
    val price: BigDecimal? = null,
    val marketValue: BigDecimal? = null,
    val gainLoss: BigDecimal? = null,
    val currency: String? = null
)

/**
 * What recording a statement would do. Nothing has been recorded.
 *
 * @property globalBroker the firm the statement names, if known
 * @property broker the caller's own broker, if exactly one fits
 * @property notShown held at [broker] but absent from the statement; a statement can be
 * partial, so no transaction is proposed for these
 */
data class ReconcilePreview(
    val globalBroker: GlobalBroker?,
    val broker: MatchedBroker?,
    val rows: List<PreviewRow>,
    val notShown: List<HeldNotShown>
)

data class MatchedBroker(
    val id: String,
    val name: String,
    val accountNumber: String?
)

/**
 * A shown holding beside what is held, and the transaction that would close the gap.
 *
 * @property trnType ADD or REDUCE; null unless [status] is READY or NEEDS_COST
 * @property quantity the absolute difference between [shown] and [held]
 * @property cost the cost of [quantity], for an ADD
 * @property costEstimated [cost] is what the holding is worth, not what was paid for it
 * @property assetId Beancounter's asset; null for a listing it does not have yet, which
 * recording creates under [assetCode]
 * @property assetCode the code Beancounter knows the asset by, e.g. BRK.B for a shown BRK/B
 * @property marketSource where [market] came from; null when there is none
 * @property listedOn the markets that list [code], when they were looked up
 */
data class PreviewRow(
    val code: String,
    val market: String?,
    val assetId: String?,
    val assetCode: String? = null,
    val assetName: String?,
    val shown: BigDecimal?,
    val held: BigDecimal,
    val trnType: TrnType?,
    val quantity: BigDecimal?,
    val cost: BigDecimal?,
    val status: RowStatus,
    val warnings: List<RowWarning>,
    val marketSource: MarketSource? = null,
    val listedOn: List<String> = emptyList(),
    val costEstimated: Boolean = false
)

/** Where a preview row's market came from, strongest first. */
enum class MarketSource {
    /** The row named it: printed on the statement or chosen by the user. */
    SHOWN,

    /** The broker already holds an asset with this code there. */
    HELD,

    /** The firm's market, which lists the code or is the best guess. */
    BROKERAGE,

    /** The only market that lists the code. */
    LISTED
}

enum class RowStatus {
    READY,
    UNCHANGED,
    NEEDS_QUANTITY,
    NEEDS_MARKET,
    UNRESOLVED,
    NEEDS_COST
}

enum class RowWarning {
    MARKET_VALUE_MISMATCH,
    GAIN_LOSS_MISMATCH
}

data class HeldNotShown(
    val assetId: String,
    val code: String,
    val market: String,
    val quantity: BigDecimal
)

data class ReconcilePreviewResponse(
    override val data: ReconcilePreview
) : Payload<ReconcilePreview>

/**
 * The rows of a previewed statement as the user confirmed them, to be recorded.
 *
 * @property uploadId identifies the uploaded statement; one upload is recorded once
 * @property tradeDate the date the transactions carry; today when absent
 * @property cash the account's opening cash balance, recorded as one deposit with [rows];
 * absent when none was given
 */
data class ConfirmedHoldings(
    val portfolioId: String,
    val brokerId: String,
    val uploadId: String,
    val tradeDate: LocalDate? = null,
    val rows: List<ConfirmedRow> = emptyList(),
    val cash: ConfirmedCash? = null
)

/**
 * Cash the account holds, deposited at the broker on the submission's date.
 *
 * @property amount more than zero
 * @property currency the ISO code of the cash, e.g. USD
 */
data class ConfirmedCash(
    val amount: BigDecimal,
    val currency: String
)

/**
 * One transaction to record. The asset is named by [assetId], or by [market] and [code]
 * for a listing Beancounter does not have yet, which recording creates.
 *
 * @property trnType ADD or REDUCE
 * @property cost the total cost of [quantity] in the asset's trade currency; an ADD needs one
 * @property tradeDate this row's date, e.g. when the holding was opened; the submission's
 * date when absent
 * @property costEstimated the previewed cost was what the holding is worth: noted on the
 * transaction, and [tradeDate] is not kept, as that cost was not paid then
 */
data class ConfirmedRow(
    val assetId: String?,
    val trnType: TrnType,
    val quantity: BigDecimal,
    val cost: BigDecimal? = null,
    val market: String? = null,
    val code: String? = null,
    val tradeDate: LocalDate? = null,
    val costEstimated: Boolean = false
) {
    /** How the row's asset is named in a message. */
    val label: String
        get() = assetId ?: "$market:$code"

    /** Named by id, or by market and code. */
    val named: Boolean
        get() = !assetId.isNullOrBlank() || (!market.isNullOrBlank() && !code.isNullOrBlank())
}

/** The holdings to suggest an opening date for, each with its cost per share. */
data class HeldSinceRequest(
    val rows: List<HeldSinceQuery> = emptyList()
)

/**
 * One holding to suggest an opening date for, named by [assetId], or by [market] and [code]
 * for a listing Beancounter does not have yet, which the suggestion creates. Its cost is given
 * either as [costPerShare] or as the total [cost] and the [quantity] it bought; svc-data
 * divides, so a client never has to.
 */
data class HeldSinceQuery(
    val assetId: String? = null,
    val costPerShare: BigDecimal? = null,
    val market: String? = null,
    val code: String? = null,
    val cost: BigDecimal? = null,
    val quantity: BigDecimal? = null
) {
    /**
     * The cost of one share; null when the quantity is zero, which has no cost per share.
     * Throws [BusinessException] unless the query gives exactly one of the two forms, or when
     * the quantity is negative or an amount is outside the range any amount has; a number like
     * 1E-999999999 is refused before any arithmetic is done on it. A cost at or below zero is
     * answered, not refused: no close matches it, so its suggestion is empty.
     */
    fun perShare(): BigDecimal? {
        val total = cost
        val units = quantity
        checkRange("cost per share", costPerShare)
        checkRange("cost", total)
        checkRange("quantity", units)
        if (units != null && units.signum() < 0) throw BusinessException("A holding's quantity cannot be negative")
        return when {
            costPerShare != null && total == null && units == null -> {
                costPerShare
            }
            costPerShare == null && total != null && units != null -> {
                if (units.signum() == 0) null else total.divide(units, PER_SHARE_SCALE, RoundingMode.HALF_UP)
            }
            else -> {
                throw BusinessException("A holding gives its cost per share, or cost and quantity")
            }
        }
    }

    companion object {
        /** Finer than any stored price, so the 10% tolerance is not moved by rounding. */
        private const val PER_SHARE_SCALE = 10

        /** No amount is finer or coarser than this many decimal places. */
        private const val MAX_SCALE = 20

        /** No amount has more digits than this. */
        private const val MAX_PRECISION = 30

        private fun checkRange(
            name: String,
            amount: BigDecimal?
        ) {
            if (amount == null) return
            if (amount.scale() !in -MAX_SCALE..MAX_SCALE || amount.precision() > MAX_PRECISION) {
                throw BusinessException("A holding's $name is out of range")
            }
        }
    }
}

/**
 * One per query, in the order asked.
 *
 * @property assetId the asset suggested for, created for a listing new to Beancounter; null
 * when the query named none that could be found or created
 * @property heldSince the first day the price came near the cost per share; null when none
 * @property before the earliest price known, when the cost is below every price since
 */
data class HeldSinceSuggestion(
    val assetId: String?,
    val heldSince: LocalDate?,
    val before: LocalDate?
)

data class HeldSinceResponse(
    override val data: List<HeldSinceSuggestion>
) : Payload<List<HeldSinceSuggestion>>