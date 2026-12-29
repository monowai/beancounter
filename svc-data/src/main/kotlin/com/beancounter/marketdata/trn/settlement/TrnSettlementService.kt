package com.beancounter.marketdata.trn.settlement

import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.TrnSaveResult
import com.beancounter.common.contracts.TrnStatusUpdateResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Broker
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.cash.AutoSettleResult
import com.beancounter.marketdata.cash.CASH
import com.beancounter.marketdata.cash.CashLegs
import com.beancounter.marketdata.portfolio.WritablePortfolios
import com.beancounter.marketdata.trn.CashTrnServices
import com.beancounter.marketdata.trn.SoleBroker
import com.beancounter.marketdata.trn.TrnChangeEffects
import com.beancounter.marketdata.trn.TrnPostProcessor
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.getOrThrow
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Single source of truth for the settle / unsettle state transition and its cash
 * side effects, so every caller behaves identically regardless of the UI or entry
 * path — manual bulk settle ([settleTransactions]), the scheduled event settle
 * ([AutoSettleService]), single and bulk unsettle ([unsettle],
 * [unsettleTransactions]).
 *
 * The per-trn core ([settle] / [unsettle]) owns the transition itself: FX
 * resolution, the status flip + persist, and the compensating cash transfer
 * (reconcile on settle; on unsettle revert the legs to PROPOSED, or delete them when the
 * trn's type does not auto-settle). The batch entry points own the
 * surrounding preconditions (future-date guard, write access, status checks)
 * and cache invalidation.
 */
@Service
@Transactional
class TrnSettlementService(
    private val trnRepository: TrnRepository,
    private val fxTransactions: FxTransactions,
    private val trnChangeEffects: TrnChangeEffects,
    private val writablePortfolios: WritablePortfolios,
    private val trnPostProcessor: TrnPostProcessor,
    private val cashTrnServices: CashTrnServices
) {
    private val log = LoggerFactory.getLogger(TrnSettlementService::class.java)

    /**
     * Settle transactions by updating their status from PROPOSED to SETTLED. Refused (403) as a
     * whole, before any is settled, when the caller may not move the cash of one of them (see
     * [TrnChangeEffects.requireWriteToCashLegs]).
     */
    fun settleTransactions(
        portfolioId: String,
        trnIds: List<String>
    ): TrnSaveResult {
        val portfolio = writablePortfolios.find(portfolioId)
        val (ahead, due) =
            inStatus(portfolio, trnIds, TrnStatus.PROPOSED)
                .partition { DateUtils.isAfterMarketToday(it.tradeDate, it.asset.market) }
        ahead.forEach { log.warn("Cannot settle transaction {} - tradeDate {} is in the future", it.id, it.tradeDate) }
        trnChangeEffects.requireWriteToCashLegs(due)
        // Null when FX can't resolve yet: that one stays PROPOSED for retry.
        val settled = due.mapNotNull { settleWithCash(portfolio, it) }
        log.info("Settled {} transactions for portfolio {}", settled.size, portfolio.code)
        val trns = settled.map { it.trn }
        trnChangeEffects.invalidate(portfolio.id, trns, settled.flatMap { it.cash.cashLegs })
        return TrnSaveResult(
            trnPostProcessor.postProcess(trns).toList(),
            settled.flatMap { trnChangeEffects.warnings(it.cash) }
        )
    }

    /** The transactions of [portfolio] among [trnIds] that are [status]. Any other is left out, with a warning. */
    private fun inStatus(
        portfolio: Portfolio,
        trnIds: List<String>,
        status: TrnStatus
    ): List<Trn> =
        trnIds.distinct().mapNotNull { trnId ->
            val trn = trnRepository.findByPortfolioIdAndId(portfolio.id, trnId).orElse(null)
            if (trn?.status != status) {
                log.warn("Transaction {} in portfolio {} is {}, not {}", trnId, portfolio.code, trn?.status, status)
            }
            trn?.takeIf { it.status == status }
        }

    /**
     * Toggle a trn from SETTLED to PROPOSED. Its auto-emitted cash legs revert to
     * PROPOSED when its type auto-settles, and are deleted when it does not (see the per-trn
     * [unsettle]). Either way they follow the trn, or nothing changes (403), as
     * [TrnChangeEffects.requireWriteToCashLegs] says. `siblings` reports the ids of the
     * legs reverted or deleted that the caller can view: after a delete they no longer exist, and
     * say only what to refresh. Both portfolios the legs were in are invalidated here.
     *
     * Idempotency: calling unsettle on a trn that isn't SETTLED throws — there's
     * no useful "transition to PROPOSED from PROPOSED" semantic.
     */
    fun unsettle(trnId: String): TrnStatusUpdateResponse {
        val parent = trnRepository.getOrThrow(trnId)
        writablePortfolios.check(parent.portfolio, "Transaction not found: $trnId")
        require(parent.status == TrnStatus.SETTLED) {
            "Cannot unsettle trn $trnId: status is ${parent.status}, expected SETTLED"
        }
        trnChangeEffects.requireWriteToCashLegs(listOf(parent))
        val (siblings, warnings) = unsettle(parent)
        trnChangeEffects.invalidate(parent.portfolio.id, listOf(parent), siblings)
        return TrnStatusUpdateResponse(
            updated = parent,
            siblings = trnChangeEffects.viewable(siblings),
            warnings = warnings
        )
    }

    /**
     * Bulk unsettle for a portfolio — the multi-select counterpart to
     * [settleTransactions]. Each SETTLED trn flows through the same per-trn
     * [unsettle] core (cash-leg cascade) as the single path, so behaviour is
     * identical regardless of UI. Non-SETTLED / missing ids are skipped with a
     * log, never aborting the batch. One case does abort it: a trn whose cash the caller may not
     * move ([TrnChangeEffects.requireWriteToCashLegs]). The batch is then refused (403) before any
     * trn is unsettled.
     */
    fun unsettleTransactions(
        portfolioId: String,
        trnIds: List<String>
    ): TrnSaveResult {
        val portfolio = writablePortfolios.find(portfolioId)
        val unsettled = inStatus(portfolio, trnIds, TrnStatus.SETTLED)
        trnChangeEffects.requireWriteToCashLegs(unsettled)
        val cash = unsettled.map(::unsettle)
        log.info("Unsettled {} transactions for portfolio {}", unsettled.size, portfolio.code)
        trnChangeEffects.invalidate(portfolio.id, unsettled, cash.flatMap { it.legs })
        return TrnSaveResult(trnPostProcessor.postProcess(unsettled).toList(), cash.flatMap { it.warnings })
    }

    /**
     * Settle one trn: resolve FX, flip PROPOSED→SETTLED, persist, and emit the
     * compensating cash transfer. Returns the settled trn, or null when FX can't
     * yet be resolved (forward-dated events) — the caller leaves it PROPOSED for
     * retry.
     */
    fun settle(
        portfolio: Portfolio,
        trn: Trn
    ): Trn? = settleWithCash(portfolio, trn)?.trn

    private fun settleWithCash(
        portfolio: Portfolio,
        trn: Trn
    ): Settled? {
        val before = trn.copy()
        try {
            // Resolve FX now that settlement is confirmed. Ingest of forward-dated
            // event trns (DIVI payDate) defers FX; providers reject future dates.
            fxTransactions.setRates(portfolio, trn)
        } catch (
            // FX providers throw a range of runtime errors (rate lookup, parse,
            // future-date rejection); any of them means "can't settle yet".
            @Suppress("TooGenericExceptionCaught")
            ex: RuntimeException
        ) {
            log.warn(
                "FX resolution failed for {} on {} — leaving PROPOSED for retry: {}",
                trn.id,
                trn.tradeDate,
                ex.message
            )
            return null
        }
        // Forward-dated trns ingest with no rate, so cashAmount was stored as zero.
        // Now that the rate is resolved, derive it before the cash legs are emitted.
        if (needsCashAmount(trn)) {
            trn.cashAmount = CashTrnServices.cashImpact(trn.trnType, trn.tradeAmount, trn.tradeCashRate)
        }
        // An event proposed before its broker could be told (svc-event knows none) takes the
        // portfolio's only broker for the asset when there is one, and that broker's cash
        // account. Done after the FX gate, so a trn left PROPOSED for retry is left untouched.
        if (trn.broker == null && SoleBroker.isEvent(trn.trnType)) {
            SoleBroker.of(trnRepository, portfolio.id, trn.asset.id, trn.tradeDate)?.let { broker ->
                trn.broker = broker
                trn.cashAsset = brokerCash(trn, broker)
            }
        }
        trn.status = TrnStatus.SETTLED
        trnRepository.save(trn)
        val cash = trnChangeEffects.syncCash(trn, before)
        cash.warnings.forEach { log.warn("Auto-settle cash for {}: {}", trn.id, it) }
        return Settled(trn, cash)
    }

    /**
     * The cash account an event settles to once it has a broker. Proposed with none, it was
     * given the generic cash balance of its currency; the broker's settlement account for that
     * currency replaces it, unless it is another user's. An account the owner chose is kept.
     */
    private fun brokerCash(
        trn: Trn,
        broker: Broker
    ): Asset? {
        val cash = trn.cashAsset
        val currency = trn.cashCurrency
        if (cash == null || currency == null || cash.marketCode != CASH) return cash
        return cashTrnServices
            .findBrokerSettlementAccount(broker.id, currency.code)
            ?.takeIf { CashTrnServices.mayPay(it, trn.portfolio.owner.id) } ?: cash
    }

    /**
     * Unsettle one trn: revert the auto-emitted cash legs to PROPOSED so status
     * moves in sync with the parent, flip the parent SETTLED→PROPOSED, persist.
     * Returns the affected cash legs. For a trn whose type auto-settles the legs stay
     * linked (not deleted) and re-settle to SETTLED when the parent settles again.
     *
     * A trn whose type does not auto-settle is the exception: nothing would settle its
     * legs again, so they are deleted, and the deleted legs are returned. Only a payslip
     * salary has such legs, emitted while salary was recorded as INCOME and swept to the
     * funding portfolio. Deleting them asks for access as [TrnChangeEffects.dropCashLegs] says: only
     * the trn's own portfolio was checked to reach here.
     */
    fun unsettle(trn: Trn): CashLegs {
        val siblings =
            if (trnChangeEffects.autoSettles(trn)) {
                trnChangeEffects.cashLegs(trn).also { revert(it.legs) }
            } else {
                trnChangeEffects.dropCashLegs(trn)
            }
        trn.status = TrnStatus.PROPOSED
        trnRepository.save(trn)
        return siblings
    }

    private fun revert(siblings: List<Trn>) {
        if (siblings.isNotEmpty()) {
            siblings.forEach { it.status = TrnStatus.PROPOSED }
            trnRepository.saveAll(siblings)
            log.info("Unsettle reverted {} auto-settled cash leg(s) to PROPOSED", siblings.size)
        }
    }

    /** A cash-impacting trn with a cash asset and a trade amount, but no cash amount yet. */
    private fun needsCashAmount(trn: Trn): Boolean {
        if (!TrnType.isCashImpacted(trn.trnType) || trn.cashAsset == null) return false
        return trn.cashAmount.compareTo(BigDecimal.ZERO) == 0 &&
            trn.tradeAmount.compareTo(BigDecimal.ZERO) != 0
    }
}

/** A settled trn, and what its settle did to its cash. */
private data class Settled(
    val trn: Trn,
    val cash: AutoSettleResult
)