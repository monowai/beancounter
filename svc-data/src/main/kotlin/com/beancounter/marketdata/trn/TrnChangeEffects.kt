package com.beancounter.marketdata.trn

import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.cash.AutoSettleResult
import com.beancounter.marketdata.cash.CashAutoSettleService
import com.beancounter.marketdata.cash.CashLegs
import com.beancounter.marketdata.cash.TradeCashLegs
import com.beancounter.marketdata.portfolio.PortfolioAccessControl
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * The step that follows every trn write: re-sync the compensating cash transfer
 * to the funding portfolio, then invalidate the performance cache of the trade's
 * portfolio and of each funding portfolio whose cash legs moved. Runs in the
 * caller's transaction.
 */
@Service
class TrnChangeEffects(
    private val cashAutoSettleService: CashAutoSettleService,
    private val tradeCashLegs: TradeCashLegs,
    private val cacheInvalidationProducer: CacheInvalidationProducer,
    private val portfolioAccessControl: PortfolioAccessControl
) {
    /**
     * Re-sync cash for each trn, in order, then invalidate (see [invalidate]).
     * Returns the non-fatal auto-settle warnings. [before] is the one trn written as it was, null
     * when the trns are new.
     */
    fun afterChange(
        portfolioId: String,
        trns: Collection<Trn>,
        before: Trn? = null
    ): List<String> {
        val synced = trns.map { syncCash(it, before) }
        invalidate(portfolioId, trns, synced.flatMap { it.cashLegs })
        val left =
            before
                ?.takeIf { synced.all { it.cashLegs.isEmpty() } }
                ?.let { trns.flatMap { trn -> tradeCashLegs.notMoved(trn, it) } }
        return synced.flatMap(::warnings) + left.orEmpty()
    }

    /**
     * Emit, reconcile or revert the trn's compensating cash legs so they mirror its
     * current values and status. A no-op for types that do not move cash. [before] is the trn as
     * it was before this write, null when it is new.
     */
    fun syncCash(
        trn: Trn,
        before: Trn?
    ): AutoSettleResult = cashAutoSettleService.emitCompensatingTransfer(trn, before)

    /** What to tell the caller of [cash]: of the funding portfolio itself, only when they can view it. */
    fun warnings(cash: AutoSettleResult): List<String> =
        cash.warnings +
            listOfNotNull(cash.overdraft?.takeIf { portfolioAccessControl.callerCanView(it.portfolio) }?.warning)

    /** The ids of those [cashLegs] that are in a portfolio the caller can view. */
    fun viewable(cashLegs: Collection<Trn>): List<String> =
        cashLegs.filter { portfolioAccessControl.callerCanView(it.portfolio) }.map { it.id }

    /** The auto-settled cash legs of [trn]. */
    fun cashLegs(trn: Trn): CashLegs = tradeCashLegs.of(trn)

    /**
     * The one check on the cash of [trns], whose own portfolios the caller may change. [after] gives
     * each as it is to be saved, when more than its status changes. Legs that follow their trade
     * ([CashAutoSettleService.follow]) go wherever the portfolio's owner chose, so they ask for
     * nothing more. Any others need write access to every portfolio they are in (403 otherwise).
     * Asked before the first of [trns] is changed.
     */
    fun requireWriteToCashLegs(
        trns: Collection<Trn>,
        after: (Trn) -> Trn = { it }
    ) {
        val holding =
            trns
                .flatMap { trn ->
                    cashLegs(trn).legs.takeUnless { cashAutoSettleService.follow(it, trn, after(trn)) }.orEmpty()
                }.map { it.portfolio }
                .distinctBy { it.id }
        if (!holding.all(portfolioAccessControl::canWrite)) {
            throw ForbiddenException("Cash of this transaction is in a portfolio you cannot change")
        }
    }

    /** True when [trn]'s type auto-settles, so its cash legs follow it through later writes. */
    fun autoSettles(trn: Trn): Boolean = cashAutoSettleService.autoSettles(trn.trnType)

    /**
     * Delete [trn]'s auto-settled cash legs and return them, for the caller to invalidate
     * (see [CashAutoSettleService.removeSiblings]). Refused (403) as [requireWriteToCashLegs]
     * says. The caller has checked [trn]'s own portfolio.
     */
    fun dropCashLegs(trn: Trn): CashLegs {
        requireWriteToCashLegs(listOf(trn))
        return cashAutoSettleService.removeSiblings(trn)
    }

    /**
     * Invalidate [portfolioId] from the earliest trade date in [trns], then each other
     * portfolio holding one of [cashLegs] from its earliest leg date, once per portfolio.
     * A balance can move cash that left before it, so then the legs in [portfolioId] count too.
     * Nothing when [trns] is empty.
     */
    fun invalidate(
        portfolioId: String,
        trns: Collection<Trn>,
        cashLegs: Collection<Trn>
    ) {
        if (trns.isEmpty()) return
        val (own, other) = cashLegs.partition { it.portfolio.id == portfolioId }
        val changed = if (trns.any { it.trnType == TrnType.BALANCE }) trns + own else trns
        invalidate(portfolioId, changed.minOf { it.tradeDate })
        other
            .groupBy { it.portfolio.id }
            .forEach { (fundingId, legs) -> invalidate(fundingId, legs.minOf { it.tradeDate }) }
    }

    fun invalidate(
        portfolioId: String,
        fromDate: LocalDate
    ) = cacheInvalidationProducer.sendTransactionEvent(portfolioId, fromDate)
}