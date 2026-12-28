package com.beancounter.marketdata.cash

import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.KeyGenUtils
import com.beancounter.marketdata.portfolio.PortfolioService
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
 * Resolution: trade.portfolio.cashPortfolioId overrides
 * owner.cashPortfolioId. null on both disables auto-settle.
 *
 * Direction:
 *   debit  types (BUY / EXPENSE / FX_BUY)   — W from master,        D into trade.portfolio
 *   credit types (SELL / DIVI / INCOME)     — W from trade.portfolio, D into master
 *
 * Grouping: each leg of the pair names its trade in [Trn.settlesTrnId], and stamps
 *           `provider = BC-AUTO`, `batch = parent.callerRef.callerId`. The unsettle /
 *           delete UI uses this to find and prompt the user to remove the cash legs.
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
 * Leg dates mirror the parent trade: it moves its cash on its trade date, so both legs do too.
 *
 * Leg status mirrors the parent trade: a PROPOSED trade emits PROPOSED legs
 * (no settled cash impact), a SETTLED trade emits SETTLED legs.
 *
 * Re-save of a trade (in-place edit or settle): any existing sibling pair is
 * deleted and re-posted, so the legs always track the current
 * amount / date / currency / status (idempotent per parent — never duplicates).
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
    private val portfolioService: PortfolioService,
    private val trnInputMapper: TrnInputMapper,
    private val trnRepository: TrnRepository,
    private val keyGenUtils: KeyGenUtils,
    private val dateUtils: DateUtils = DateUtils()
) {
    private val log = LoggerFactory.getLogger(CashAutoSettleService::class.java)

    fun emitCompensatingTransfer(trade: Trn): AutoSettleResult {
        val masterId = fundingPortfolioId(trade) ?: return AutoSettleResult()

        // A funding portfolio IS configured, so from here on a skip is
        // surfaced as a warning rather than silently swallowed — the user
        // opted into central funding and the trade wasn't settled (#1040).
        val cashAsset = trade.cashAsset ?: return skipped(trade, "has no settlement account")
        if (trade.cashAmount.signum() == 0) {
            return skipped(trade, "has zero cash amount")
        }

        // findOrNull (not find) — stream-consumer threads have no JWT, and
        // `find` calls `canView` which throws via `systemUserService.getOrThrow()`.
        // That exception used to be swallowed by `runCatching`, but the outer
        // `TrnService.save` `@Transactional` had already been marked
        // rollback-only, so the commit blew up with UnexpectedRollbackException
        // (DATA-4Z). The auto-settle path is system-internal — owner-scope
        // is enforced upstream when the trade itself is saved.
        val master =
            portfolioService.findOrNull(masterId)
                ?: return AutoSettleResult(
                    warnings = listOf("Cash portfolio $masterId not found; auto-settle skipped")
                )

        val isDebit = trade.trnType in cashDebitTypes
        val ccy = trade.cashCurrency?.code ?: cashAsset.market.currency.code

        // Central-funding was opted into, so we always post the transfer to keep
        // both ledgers balanced. When the master has never held this currency the
        // withdrawal overdraws it (negative balance) — warn, but don't drop the
        // leg and leave the trade portfolio silently unbalanced.
        val warnings = mutableListOf<String>()
        if (isDebit && !masterHasCashHistory(master.id, cashAsset.id)) {
            warnings +=
                "Cash portfolio ${master.code} has no prior $ccy balance; " +
                "auto-settle will overdraw it"
            log.warn("auto_settle_overdraw: trade={} master={} ccy={}", trade.id, master.code, ccy)
        }

        val groupBatch =
            trade.callerRef?.callerId
                ?: return AutoSettleResult(
                    warnings = warnings + "Trade ${trade.id} missing callerId; auto-settle skipped"
                )
        val amount = trade.cashAmount.abs()

        val fromPortfolio = if (isDebit) master else trade.portfolio
        val toPortfolio = if (isDebit) trade.portfolio else master

        // Reconcile: if a pair already exists for this parent (an edit re-saving
        // a SETTLED trade), delete it before re-posting so the legs track the
        // current amount/date/currency — prevents both stale legs and a
        // duplicated pair (idempotent per parent).
        val stale = findSiblings(trade)
        if (stale.isNotEmpty()) trnRepository.deleteAll(stale)

        fun leg(type: TrnType) =
            cashLegInput(
                cashAssetId = cashAsset.id,
                trnType = type,
                amount = amount,
                currency = ccy,
                tradeDate = trade.tradeDate,
                settleDate = trade.settleDate,
                // Legs mirror the parent trade's status so settled/proposed move
                // in sync — a PROPOSED trade carries PROPOSED cash legs (no settled
                // cash impact), a SETTLED trade carries SETTLED legs.
                status = trade.status,
                comments = "Auto-settle for ${trade.trnType} ${trade.asset.code}",
                callerRef = autoCallerRef(groupBatch),
                tradeCashRate = BigDecimal.ONE
            )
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
        return AutoSettleResult(transactions = saved, warnings = warnings, replaced = stale)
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

    /**
     * The W+D pair emitted by an earlier auto-settle for this [parent] trade. A caller id is unique
     * only per provider and batch, so other trades can share it.
     */
    fun findSiblings(parent: Trn): List<Trn> =
        trnRepository.findBySettlesTrnId(parent.id).ifEmpty { findUnlinkedSiblings(parent) }

    /**
     * Legs posted before a leg named its trade, by the trade's caller id: a pair with one side in
     * [parent]'s own portfolio. When other trades have the same caller id, only a pair of the
     * owner's own counts, and only when the owner has no other such trade.
     */
    private fun findUnlinkedSiblings(parent: Trn): List<Trn> {
        val callerId = parent.callerRef?.callerId ?: return emptyList()
        val unlinked =
            trnRepository
                .findByCallerRefProviderAndCallerRefBatch(AUTO_PROVIDER, callerId)
                .filter { it.settlesTrnId == null }
        if (unlinked.isEmpty()) return unlinked
        val ownerId = parent.portfolio.owner.id
        val others = trnRepository.findByTradeCallerId(callerId).filter { it.id != parent.id }
        val legs =
            when {
                others.isEmpty() -> unlinked
                others.any { it.portfolio.owner.id == ownerId } -> emptyList()
                else -> unlinked.filter { it.portfolio.owner.id == ownerId }
            }
        val (own, funding) = legs.partition { it.portfolio.id == parent.portfolio.id }
        return if (own.isEmpty() || funding.isEmpty()) emptyList() else legs
    }

    /** True when a trn of [trnType] moves cash to or from a funding portfolio. */
    fun autoSettles(trnType: TrnType): Boolean = trnType in triggerTypes

    /**
     * Deletes the pair an earlier auto-settle emitted for [parent], and returns it. For a parent
     * no later write would reconcile: a payslip's salary was swept to the funding portfolio
     * while it was INCOME, and as a DEPOSIT it does not auto-settle. Removing
     * them returns the cash to the parent's portfolio.
     *
     * Deleting needs write access to the parent's portfolio and to every portfolio holding a leg,
     * the funding portfolio included: [mayWrite] answers for the caller, and when it refuses any
     * of them nothing is deleted and [ForbiddenException] is thrown. Some callers get here with
     * view access only, so the check sits with the delete.
     */
    fun removeSiblings(
        parent: Trn,
        mayWrite: (Portfolio) -> Boolean
    ): List<Trn> {
        val siblings = findSiblings(parent)
        if (siblings.isEmpty()) return siblings
        val refused = (listOf(parent.portfolio) + siblings.map { it.portfolio }).firstOrNull { !mayWrite(it) }
        if (refused != null) {
            throw ForbiddenException("You cannot change portfolio ${refused.code}")
        }
        trnRepository.deleteAll(siblings)
        return siblings
    }

    /**
     * The funding portfolio that settles [trade]'s cash, or null when the trade type does not
     * auto-settle, no funding portfolio is configured, or the trade sits in the funding portfolio.
     */
    private fun fundingPortfolioId(trade: Trn): String? {
        val portfolio = trade.portfolio
        val masterId = portfolio.cashPortfolioId ?: portfolio.owner.cashPortfolioId
        return masterId.takeIf { trade.trnType in triggerTypes && it != portfolio.id }
    }

    private fun autoCallerRef(batch: String) =
        CallerRef(
            provider = AUTO_PROVIDER,
            batch = batch,
            callerId = keyGenUtils.id
        )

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
        const val AUTO_PROVIDER = CallerRef.AUTO_SETTLE

        private val triggerTypes =
            setOf(
                TrnType.BUY,
                TrnType.SELL,
                TrnType.DIVI,
                TrnType.INCOME,
                TrnType.EXPENSE,
                TrnType.FX_BUY
            )
        private val cashDebitTypes =
            setOf(TrnType.BUY, TrnType.EXPENSE, TrnType.FX_BUY)
    }
}

/**
 * [transactions] are the legs just posted; [replaced] the stale legs deleted to make way
 * for them. Both sets are cash the re-sync moved, possibly in the funding portfolio.
 */
data class AutoSettleResult(
    val transactions: List<Trn> = emptyList(),
    val warnings: List<String> = emptyList(),
    val replaced: List<Trn> = emptyList()
) {
    /** Every cash leg the re-sync wrote or removed. */
    val cashLegs: List<Trn> get() = replaced + transactions
}