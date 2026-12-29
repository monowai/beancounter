package com.beancounter.marketdata.trn

import com.beancounter.common.model.Trn
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.cash.AutoSettleResult
import com.beancounter.marketdata.cash.CashAutoSettleService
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
    private val cacheInvalidationProducer: CacheInvalidationProducer,
    private val portfolioAccessControl: PortfolioAccessControl
) {
    /**
     * Re-sync cash for each trn, in order, then invalidate (see [invalidate]).
     * [removed] are cash legs deleted before the change, whose portfolios are invalidated too.
     * Returns the non-fatal auto-settle warnings.
     */
    fun afterChange(
        portfolioId: String,
        trns: Collection<Trn>,
        removed: Collection<Trn> = emptyList()
    ): List<String> {
        val synced = trns.map { syncCash(it) }
        invalidate(portfolioId, trns, removed + synced.flatMap { it.cashLegs })
        return synced.flatMap { it.warnings }
    }

    /**
     * Emit, reconcile or revert the trn's compensating cash legs so they mirror its
     * current values and status. A no-op for types that do not move cash.
     */
    fun syncCash(trn: Trn): AutoSettleResult = cashAutoSettleService.emitCompensatingTransfer(trn)

    /** The auto-settled cash legs linked to [trn]. */
    fun cashLegs(trn: Trn): List<Trn> = cashAutoSettleService.findSiblings(trn)

    /** True when [trn]'s type auto-settles, so its cash legs follow it through later writes. */
    fun autoSettles(trn: Trn): Boolean = cashAutoSettleService.autoSettles(trn.trnType)

    /**
     * Delete [trn]'s auto-settled cash legs and return them, for the caller to invalidate
     * (see [CashAutoSettleService.removeSiblings]). Refused (403) when there are legs to delete
     * and the caller lacks write access to [trn]'s portfolio or to a portfolio holding one of them.
     */
    fun dropCashLegs(trn: Trn): List<Trn> = cashAutoSettleService.removeSiblings(trn, portfolioAccessControl::canWrite)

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