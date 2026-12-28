package com.beancounter.marketdata.trn

import com.beancounter.common.contracts.TrnDeleteResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.contracts.TrnSaveResult
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.marketdata.payslip.PayslipLegs
import com.beancounter.marketdata.portfolio.WritablePortfolios
import com.beancounter.marketdata.trn.analysis.TrnAnalysisService
import com.beancounter.marketdata.trn.broker.TrnBrokerService
import com.beancounter.marketdata.trn.settlement.TrnSettlementService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.util.function.Consumer

/**
 * Core service for transaction writes (create / patch / delete / purge).
 *
 * Reads live in [TrnFinder] (portfolio-scoped) and [TrnQueryService] (asset /
 * event). Settle / unsettle lifecycle lives in [TrnSettlementService]. Shared
 * read-time processing lives in [TrnPostProcessor]. Broker operations live in
 * [TrnBrokerService]; investment/income analysis in [TrnAnalysisService].
 */
@Service
@Transactional
class TrnService(
    private val trnRepository: TrnRepository,
    private val trnInputMapper: TrnInputMapper,
    private val writablePortfolios: WritablePortfolios,
    private val trnChangeEffects: TrnChangeEffects,
    private val trnFinder: TrnFinder
) {
    private val log = LoggerFactory.getLogger(TrnService::class.java)

    fun save(
        portfolioId: String,
        trnRequest: TrnRequest
    ): Collection<Trn> {
        val portfolio = writablePortfolios.find(portfolioId)
        return save(portfolio, trnRequest)
    }

    fun save(
        portfolio: Portfolio,
        trnRequest: TrnRequest
    ): Collection<Trn> = saveWithResult(portfolio, trnRequest).trns

    fun saveWithResult(
        portfolioId: String,
        trnRequest: TrnRequest
    ): TrnSaveResult = saveWithResult(writablePortfolios.find(portfolioId), trnRequest)

    /**
     * Persist trns and return them along with any non-fatal warnings raised
     * during auto-settle (e.g. cash funding portfolio has no balance in the
     * trade currency). Controllers wrap the warnings into [TrnResponse] so
     * the UI can surface them; legacy callers (CashTransferService etc.)
     * use the [save] overload that only returns the trns.
     */
    fun saveWithResult(
        portfolio: Portfolio,
        trnRequest: TrnRequest
    ): TrnSaveResult {
        val saved =
            trnRepository.saveAll(
                trnInputMapper.convert(portfolio, trnRequest)
            )
        // Asset hydration happens via AssetEntityListener @PostLoad on every load —
        // saveAll returns entities whose asset reference was already hydrated upstream.
        val results: MutableCollection<Trn> = mutableListOf()
        saved.forEach(Consumer { e: Trn -> results.add(e) })
        // Auto-settle cash to the linked funding portfolio. A compensating pair's
        // status mirrors the parent — a PROPOSED trade carries PROPOSED legs (no
        // settled cash impact), a SETTLED trade carries SETTLED legs. Settling later
        // reconciles them to SETTLED. Non-trigger types (DEPOSIT/WITHDRAWAL etc.)
        // no-op, so no recursion.
        val warnings = trnChangeEffects.afterChange(portfolio.id, results)
        if (trnRequest.data.size == 1) {
            log.trace(
                "Wrote 1 transaction asset: ${trnRequest.data[0].assetId}, portfolio: ${portfolio.code}"
            )
        } else {
            log.trace(
                "Wrote ${results.size}/${trnRequest.data.size} transactions for ${portfolio.code}"
            )
        }
        return TrnSaveResult(results.toList(), warnings)
    }

    fun purge(portfolioId: String): Long {
        val portfolio = writablePortfolios.find(portfolioId)
        return purge(portfolio)
    }

    /**
     * Purge transactions for a portfolio.
     */
    fun purge(portfolio: Portfolio): Long {
        log.debug("Purging transactions for {}", portfolio.code)
        val count = trnRepository.deleteByPortfolioId(portfolio.id)
        trnChangeEffects.invalidate(portfolio.id, LocalDate.MIN)
        return count
    }

    /**
     * Delete one trn and surface its auto-settled siblings (without cascading).
     * The UI uses [TrnDeleteResponse.siblings] to prompt the user before
     * issuing follow-up DELETEs for the W+D cash legs. A leg in a portfolio the caller may not
     * change is the exception: they could not delete it, so it goes with the trade. It is among the
     * deleted ids when they can view it. See [TrnChangeEffects.requireWriteToCashLegs] for what is refused.
     */
    fun deleteWithSiblings(trnId: String): TrnDeleteResponse {
        val parent = trnRepository.getOrThrow(trnId)
        writablePortfolios.check(parent.portfolio, "Transaction not found: $trnId")
        refusePayslipLeg(parent)
        trnChangeEffects.requireWriteToCashLegs(listOf(parent))
        val (legs, warnings) = trnChangeEffects.cashLegs(parent)
        val (siblings, dropped) = legs.partition { writablePortfolios.isWritable(it.portfolio) }
        trnRepository.deleteAll(dropped + parent)
        trnChangeEffects.invalidate(parent.portfolio.id, listOf(parent), dropped)
        return TrnDeleteResponse(
            listOf(parent.id) + trnChangeEffects.viewable(dropped),
            siblings.map { it.id },
            warnings
        )
    }

    fun patch(
        portfolioId: String,
        trnId: String,
        trnInput: TrnInput
    ): TrnResponse {
        val portfolio = writablePortfolios.find(portfolioId)
        return patch(portfolio, trnId, trnInput)
    }

    fun patch(
        portfolio: Portfolio,
        trnId: String,
        trnInput: TrnInput
    ): TrnResponse {
        val existing = trnFinder.getPortfolioTrn(trnId).iterator().next()
        // It may be in another portfolio than the one it is saved to.
        writablePortfolios.check(existing.portfolio, "Trn not found: $trnId")
        refusePayslipLeg(existing)
        return patch(portfolio, existing, trnInput)
    }

    /**
     * Update [existing] from [trnInput]. It does not check access to [portfolio]: the caller must
     * have found [existing] within it, so it stays internal to this module. Its cash legs follow,
     * as [TrnChangeEffects.requireWriteToCashLegs] says.
     */
    internal fun patch(
        portfolio: Portfolio,
        existing: Trn,
        trnInput: TrnInput
    ): TrnResponse {
        val before = existing.copy()
        val trn =
            trnInputMapper.map(
                portfolio,
                trnInput,
                existing
            )
        trnChangeEffects.requireWriteToCashLegs(listOf(before)) { trn }
        trnRepository.save(trn)
        // Re-sync the compensating cash transfer to the edited values — reconcile
        // deletes any stale pair and re-posts so the legs track the new
        // amount/date/currency AND the new status. Editing a SETTLED trade down to
        // PROPOSED must revert its legs to PROPOSED too (not orphan them settled).
        val warnings = trnChangeEffects.afterChange(portfolio.id, listOf(trn), before)
        return TrnResponse(arrayListOf(trn), warnings)
    }

    companion object {
        const val CASH_LEG = "The cash side of a trade is recorded with the trade"
        const val PAYSLIP_LEG = "This transaction is part of a payslip; amend or delete the payslip instead"

        /** A payslip leg changes only with its payslip (PayslipService), never on its own. */
        fun refusePayslipLeg(trn: Trn) {
            if (trn.callerRef?.provider == PayslipLegs.PROVIDER) throw BusinessException(PAYSLIP_LEG)
        }

        /** The cash legs of a trade are posted with it, never as plain transactions. */
        fun refuseCashLegs(trnRequest: TrnRequest) {
            if (trnRequest.data.any { it.callerRef.provider == CallerRef.AUTO_SETTLE }) {
                throw BusinessException(CASH_LEG)
            }
        }

        /** Payslip legs are recorded through /payslips, never posted as plain transactions. */
        fun refusePayslipLegs(trnRequest: TrnRequest) {
            if (trnRequest.data.any { it.callerRef.provider == PayslipLegs.PROVIDER }) {
                throw BusinessException(PAYSLIP_LEG)
            }
        }
    }
}