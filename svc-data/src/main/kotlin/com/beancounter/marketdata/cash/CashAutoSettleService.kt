package com.beancounter.marketdata.cash

import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.portfolio.FundingPortfolios
import com.beancounter.marketdata.trn.TrnInputMapper
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.settlement.cashLegInput
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Emits a compensating cash transfer (WITHDRAWAL + DEPOSIT) when a
 * cash-impacting trade is saved against a portfolio that points (directly or
 * via its owner's default) at a funding portfolio.
 *
 * Resolution: trade.cashPortfolioId, which the person chose for that trade, overrides
 * trade.portfolio.cashPortfolioId, which overrides owner.cashPortfolioId. null on all disables
 * auto-settle, and so does the trade's own portfolio.
 *
 * Direction:
 *   debit  types (BUY / EXPENSE / FX_BUY)   — W from master,        D into trade.portfolio
 *   credit types (SELL / DIVI / INCOME)     — W from trade.portfolio, D into master
 *
 * Grouping: each leg of the pair names its trade in [Trn.settlesTrnId], and stamps
 *           `provider = BC-AUTO`, `batch = parent.callerRef.callerId`. Settling,
 *           unsettling or editing the trade takes them along; deleting it surfaces them
 *           for the person to delete (see [com.beancounter.marketdata.trn.TrnService.deleteWithSiblings]).
 *
 * Skip conditions (no transactions emitted; warnings may be returned):
 *   - non-trigger trnType — silent, no warning (auto-settle is opt-in via
 *     funding portfolio, this isn't a settlement-eligible type)
 *   - no funding portfolio resolved, or master == trade.portfolio — silent,
 *     no warning (auto-settle simply isn't configured for this trade)
 *   - cashAsset null or cashAmount == 0, evaluated AFTER a funding portfolio
 *     is confirmed — returns a warning, since the user opted into central
 *     funding but the trade can't be settled (e.g. #1040: brokerId set but
 *     no settlement account/currency resolved a cash asset)
 *
 * Leg dates mirror the parent trade: it moves its cash on its trade date, so both legs do too,
 * unless the funding account's balance was set before the trade settled (see [CashLegDates]).
 * Recording such a balance moves the legs already posted.
 *
 * Leg status mirrors the parent trade: a PROPOSED trade emits PROPOSED legs
 * (no settled cash impact), a SETTLED trade emits SETTLED legs.
 *
 * Re-save of a trade (in-place edit or settle): its existing pair (see [TradeCashLegs]) is
 * deleted and re-posted, so the legs always track the current
 * amount / date / currency / status (idempotent per parent — never duplicates).
 * When the trade is skipped now, its earlier pair stays as it was, unless the person chose to have
 * the trade's own portfolio pay: then the pair is deleted.
 *
 * When it is not certain whose an older pair is, no pair is posted or deleted and a warning is returned.
 * A new trade never takes an older pair: it posts its own, with a warning when one has no trade.
 *
 * Debit case where master has never held this cash asset: the transfer is
 * still posted (central funding was opted into) and the master is allowed to
 * overdraw; a warning is returned so the negative balance is surfaced.
 *
 * Not to be confused with [com.beancounter.marketdata.trn.settlement.AutoSettleService] —
 * that class is the scheduled job which settles due PROPOSED DIVI/SPLIT trns.
 */
@Service
class CashAutoSettleService(
    private val fundingPortfolios: FundingPortfolios,
    private val trnInputMapper: TrnInputMapper,
    private val trnRepository: TrnRepository,
    private val keyGenUtils: KeyGenUtils,
    private val tradeCashLegs: TradeCashLegs,
    private val dateUtils: DateUtils = DateUtils()
) {
    private val log = LoggerFactory.getLogger(CashAutoSettleService::class.java)
    private val cashLegDates = CashLegDates(trnRepository)

    /** [before] is the trade as it was before this write, or null for a new one; see [TradeCashLegs]. */
    fun emitCompensatingTransfer(
        trade: Trn,
        before: Trn?
    ): AutoSettleResult {
        if (trade.trnType == TrnType.BALANCE && trade.status == TrnStatus.SETTLED) return cashLegDates.follow(trade)
        val masterId = fundingPortfolioId(trade) ?: return AutoSettleResult(tradeCashLegs.takeBack(trade, before))

        // A funding portfolio IS configured, so from here on a skip is
        // surfaced as a warning rather than silently swallowed — the user
        // opted into central funding and the trade wasn't settled (#1040).
        val cashAsset = trade.cashAsset ?: return skipped(trade, "has no settlement account")
        if (trade.cashAmount.signum() == 0) {
            return skipped(trade, "has zero cash amount")
        }

        // FundingPortfolios, not PortfolioService.find — stream-consumer threads have no JWT, and
        // `find` calls `canView` which throws via `systemUserService.getOrThrow()`.
        // That exception used to be swallowed by `runCatching`, but the outer
        // `TrnService.save` `@Transactional` had already been marked
        // rollback-only, so the commit blew up with UnexpectedRollbackException
        // (DATA-4Z). So the funding portfolio is checked against the owner of
        // the trade's portfolio, not a caller.
        val master =
            fundingPortfolios.find(masterId, trade.portfolio.owner)
                ?: return AutoSettleResult(
                    warnings = listOf("Cash portfolio $masterId not found; auto-settle skipped")
                )

        val groupBatch = trade.callerRef?.callerId ?: return skipped(trade, "has no caller id")
        // Reconcile: if a pair already exists for this parent (an edit re-saving
        // a SETTLED trade), delete it before re-posting so the legs track the
        // current amount/date/currency — prevents both stale legs and a
        // duplicated pair (idempotent per parent).
        val (stale, doubt) = before?.let { tradeCashLegs.of(trade, it) } ?: CashLegs()
        if (doubt.isNotEmpty()) return AutoSettleResult(warnings = doubt)
        val leftBehind = if (before == null) tradeCashLegs.leftBehind(trade) else emptyList()
        return post(trade, master, cashAsset, groupBatch, stale).copy(warnings = leftBehind)
    }

    /** Posts [trade]'s pair between its portfolio and [master], in place of the [stale] one. */
    private fun post(
        trade: Trn,
        master: Portfolio,
        cashAsset: Asset,
        groupBatch: String,
        stale: List<Trn>
    ): AutoSettleResult {
        val isDebit = trade.trnType in cashDebitTypes
        val ccy = trade.cashCurrency?.code ?: cashAsset.market.currency.code

        // Central-funding was opted into, so we always post the transfer to keep
        // both ledgers balanced. When the master has never held this currency the
        // withdrawal overdraws it (negative balance) — warn, but don't drop the
        // leg and leave the trade portfolio silently unbalanced.
        val overdraft =
            if (isDebit && !masterHasCashHistory(master.id, cashAsset.id)) {
                log.warn("auto_settle_overdraw: trade={} master={} ccy={}", trade.id, master.code, ccy)
                Overdraft(master, ccy)
            } else {
                null
            }

        val amount = trade.cashAmount.abs()

        val fromPortfolio = if (isDebit) master else trade.portfolio
        val toPortfolio = if (isDebit) trade.portfolio else master

        if (stale.isNotEmpty()) trnRepository.deleteAll(stale)

        val days = cashLegDates.of(trade, trade.settleDate, cashAsset.id, trade.portfolio.id, master.id)

        fun leg(type: TrnType) =
            cashLegInput(
                cashAssetId = cashAsset.id,
                trnType = type,
                amount = amount,
                currency = ccy,
                tradeDate = if (type == ownSide(trade)) days.own else days.funding,
                // Legs mirror the parent trade's status so settled/proposed move
                // in sync — a PROPOSED trade carries PROPOSED cash legs (no settled
                // cash impact), a SETTLED trade carries SETTLED legs.
                status = trade.status,
                comments = legDescription(trade),
                callerRef = CallerRef(CallerRef.AUTO_SETTLE, groupBatch, keyGenUtils.id),
                tradeCashRate = BigDecimal.ONE
            ).copy(settleDate = trade.settleDate)
        val withdrawalInput = leg(TrnType.WITHDRAWAL)
        val depositInput = leg(TrnType.DEPOSIT)

        val withdrawal = convertLeg(trade, fromPortfolio, withdrawalInput)
        val deposit = convertLeg(trade, toPortfolio, depositInput)

        val saved = trnRepository.saveAll(listOf(withdrawal, deposit)).toList()
        log.debug(
            "auto_settle_emitted: trade={} pair=[{},{}] group={}",
            trade.id,
            saved[0].id,
            saved[1].id,
            groupBatch
        )
        return AutoSettleResult(transactions = saved, replaced = stale, overdraft = overdraft)
    }

    /**
     * A skip result carrying one warning. [reason] is a lowercase verb phrase with no trailing
     * punctuation ("has zero cash amount"); it is inserted between the trade label and
     * "; cash auto-settle skipped".
     */
    private fun skipped(
        trade: Trn,
        reason: String
    ) = AutoSettleResult(
        warnings =
            listOf(
                "Trade ${trade.id} (${trade.trnType} ${trade.asset.code}) $reason; " +
                    "cash auto-settle skipped"
            )
    )

    private fun convertLeg(
        trade: Trn,
        portfolio: Portfolio,
        input: TrnInput
    ): Trn =
        trnInputMapper
            .convert(portfolio, TrnRequest(portfolio.id, listOf(input)))
            .single()
            .apply { settlesTrnId = trade.id }

    /** True when a trn of [trnType] moves cash to or from a funding portfolio. */
    fun autoSettles(trnType: TrnType): Boolean = trnType in triggerTypes

    /**
     * Deletes the pair an earlier auto-settle emitted for [parent], and returns it. For a parent
     * no later write would reconcile: a payslip's salary was swept to the funding portfolio
     * while it was INCOME, and as a DEPOSIT it does not auto-settle. Removing
     * them returns the cash to the parent's portfolio.
     *
     * It asks for no access: [com.beancounter.marketdata.trn.TrnChangeEffects.dropCashLegs] does.
     */
    fun removeSiblings(parent: Trn): CashLegs = tradeCashLegs.remove(parent)

    /**
     * Whether [legs] follow [trade], whoever changes it, to be saved as [after] (itself when only its
     * status changes or it is deleted). They do while the pair was posted for it where it is now, and
     * each portfolio a leg is in has the same owner. A trade that moves to
     * another portfolio, is to be paid by another one, or is edited to one that posts no cash, does
     * not take them along. Nor does one whose type posts none (see [removeSiblings]).
     */
    fun follow(
        legs: List<Trn>,
        trade: Trn,
        after: Trn
    ): Boolean =
        autoSettles(trade.trnType) &&
            legs.arePostedFor(trade) &&
            legs.all { fundingPortfolios.find(it.portfolio.id, trade.portfolio.owner) != null } &&
            (
                after === trade ||
                    (after.portfolio.id == trade.portfolio.id && !choosesAnother(after, trade) && posts(after))
            )

    /** Whether a write of [trade] posts a pair. */
    private fun posts(trade: Trn): Boolean =
        trade.cashAsset != null &&
            trade.cashAmount.signum() != 0 &&
            trade.callerRef?.callerId != null &&
            fundingPortfolioId(trade)?.let { fundingPortfolios.find(it, trade.portfolio.owner) } != null

    /**
     * The funding portfolio that settles [trade]'s cash, or null when the trade type does not
     * auto-settle, no funding portfolio is configured, or the trade sits in the funding portfolio.
     */
    private fun fundingPortfolioId(trade: Trn): String? {
        val portfolio = trade.portfolio
        val masterId = trade.cashPortfolioId ?: portfolio.cashPortfolioId ?: portfolio.owner.cashPortfolioId
        return masterId.takeIf { trade.trnType in triggerTypes && it != portfolio.id }
    }

    // Uses the cash-ladder query, which matches when t.cashAsset.id == cashAssetId
    // (covers DEPOSIT/WITHDRAWAL/BUY/SELL/DIVI/INCOME/EXPENSE) OR
    // (t.asset.id == cashAssetId AND trnType is FX_BUY or BALANCE). Returning isNotEmpty()
    // means "master has ever moved this currency through it".
    //
    // NOTE: presence != positive balance. A precise balance check (sum signed
    // cashAmount > 0) is a follow-up; for now any history unblocks auto-settle.
    private fun masterHasCashHistory(
        portfolioId: String,
        cashAssetId: String
    ): Boolean =
        trnRepository
            .findByPortfolioIdAndCashAssetId(
                portfolioId,
                cashAssetId,
                dateUtils.date,
                TrnStatus.SETTLED
            ).isNotEmpty()

    companion object {
        internal val triggerTypes =
            setOf(
                TrnType.BUY,
                TrnType.SELL,
                TrnType.DIVI,
                TrnType.INCOME,
                TrnType.EXPENSE,
                TrnType.FX_BUY
            )
        internal val cashDebitTypes =
            setOf(TrnType.BUY, TrnType.EXPENSE, TrnType.FX_BUY)
    }
}

/**
 * [transactions] are the legs just posted; [replaced] the stale legs deleted, to make way
 * for them or because no funding portfolio pays any more. Both sets are cash the re-sync
 * moved, possibly in the funding portfolio.
 * [overdraft] is set when they overdraw it, and is only for those who can view that portfolio.
 */
data class AutoSettleResult(
    val transactions: List<Trn> = emptyList(),
    val warnings: List<String> = emptyList(),
    val replaced: List<Trn> = emptyList(),
    val overdraft: Overdraft? = null
) {
    /** [removed] legs, with none in their place. */
    constructor(removed: CashLegs) : this(warnings = removed.warnings, replaced = removed.legs)

    /** Every cash leg the re-sync wrote or removed. */
    val cashLegs: List<Trn> get() = replaced + transactions
}

/** A funding [portfolio] that paid in [currency], of which it never held any. */
data class Overdraft(
    val portfolio: Portfolio,
    val currency: String
) {
    val warning: String
        get() = "Cash portfolio ${portfolio.code} has no prior $currency balance; auto-settle will overdraw it"
}

/**
 * What the cash legs of [trade] say. The comment of an expense or income is what the person said it
 * was for; that of any other trade is a note, which does not name it.
 */
private fun legDescription(trade: Trn): String =
    trade.comments?.takeIf { trade.trnType in describedTypes && it.isNotBlank() }
        ?: "Auto-settle for ${trade.trnType} ${trade.asset.displayCode}"

private val describedTypes = setOf(TrnType.EXPENSE, TrnType.INCOME)