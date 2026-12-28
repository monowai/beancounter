package com.beancounter.marketdata.trn

import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.model.Trn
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
        return synced.flatMap { it.warnings }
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

    /** The auto-settled cash legs of [trn]. */
    fun cashLegs(trn: Trn): CashLegs = tradeCashLegs.of(trn)

    /**
     * Refused (403) unless the caller may change every portfolio that holds a cash leg of [trns]: a
     * leg moves with its transaction. [edited] is one of them as it is about to be saved: the
     * portfolio its new cash goes to is asked for too. Asked before the first of them is changed.
     */
    fun requireWriteToCashLegs(
        trns: Collection<Trn>,
        edited: Trn? = null
    ) {
        val holding = trns.flatMap { cashLegs(it).legs }.map { it.portfolio }
        val receiving = edited?.let(cashAutoSettleService::postsTo)
        if (!(holding + listOfNotNull(receiving)).distinctBy { it.id }.all(portfolioAccessControl::canWrite)) {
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
     * Nothing when [trns] is empty.
     */
    fun invalidate(
        portfolioId: String,
        trns: Collection<Trn>,
        cashLegs: Collection<Trn>
    ) {
        val fromDate = trns.minOfOrNull { it.tradeDate } ?: return
        invalidate(portfolioId, fromDate)
        cashLegs
            .filter { it.portfolio.id != portfolioId }
            .groupBy { it.portfolio.id }
            .forEach { (fundingId, legs) -> invalidate(fundingId, legs.minOf { it.tradeDate }) }
    }

    fun invalidate(
        portfolioId: String,
        fromDate: LocalDate
    ) = cacheInvalidationProducer.sendTransactionEvent(portfolioId, fromDate)
}