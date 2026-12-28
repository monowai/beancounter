package com.beancounter.marketdata.trn

import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.cash.CashAutoSettleService.Companion.AUTO_PROVIDER
import com.beancounter.marketdata.cash.ladder.AccountLedger
import com.beancounter.marketdata.cash.ladder.LadderOrder
import com.beancounter.marketdata.cash.ladder.LedgerEntry
import com.beancounter.marketdata.payslip.PayslipLegs
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.trn.settlement.TrnSettlementService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Read-only finders for transactions scoped to a portfolio, status, model or cash
 * asset. Finders across the current user's portfolios live in [UserTrnFinder];
 * mutations and lifecycle live in [TrnService] and [TrnSettlementService];
 * asset/event queries live in [TrnQueryService].
 */
@Service
@Transactional
class TrnFinder(
    private val trnRepository: TrnRepository,
    private val portfolioService: PortfolioService,
    private val dateUtils: DateUtils,
    private val trnPostProcessor: TrnPostProcessor
) {
    private val log = LoggerFactory.getLogger(TrnFinder::class.java)

    fun getPortfolioTrn(trnId: String): Collection<Trn> {
        val trn = trnRepository.findById(trnId)
        if (trn.isEmpty || !portfolioService.canView(trn.get().portfolio)) {
            throw NotFoundException("Trn not found: $trnId")
        }
        val result = trn.map { transaction: Trn -> trnPostProcessor.postProcess(setOf(transaction)) }
        return result.get()
    }

    /**
     * The trade an auto-settle cash leg settles, so the leg is edited through it.
     * Not found when [legId] is not a leg the caller can view.
     */
    fun findSettledTrade(legId: String): Collection<Trn> {
        val leg =
            trnRepository
                .findById(legId)
                .filter { portfolioService.canView(it.portfolio) }
                .orElseThrow { NotFoundException("Auto-settle leg not found: $legId") }
        val legRef =
            leg.callerRef.takeIf { it?.provider == AUTO_PROVIDER }
                ?: throw NotFoundException("Auto-settle leg not found: $legId")
        val trade =
            trnRepository
                .settledBy(leg, legRef.batch)
                .filter { portfolioService.canView(it.portfolio) }
        if (trade.size != 1) throw NotFoundException("Settled trade not found for: $legId")
        return trnPostProcessor.postProcess(trade)
    }

    /**
     * The trade [leg] names or, for one that names none, those of its [callerId]: its owner's when
     * several share it.
     */
    private fun TrnRepository.settledBy(
        leg: Trn,
        callerId: String
    ): List<Trn> {
        leg.settlesTrnId?.let { return findAllById(listOf(it)).toList() }
        val trades = findByTradeCallerId(callerId)
        return if (trades.size == 1) trades else trades.filter { it.portfolio.owner.id == leg.portfolio.owner.id }
    }

    fun findForPortfolio(
        portfolioId: String,
        tradeDate: LocalDate
    ): Collection<Trn> {
        val portfolio = portfolioService.find(portfolioId)
        return findForPortfolio(portfolio, tradeDate)
    }

    fun findForPortfolio(
        portfolio: Portfolio,
        tradeDate: LocalDate
    ): Collection<Trn> {
        val results =
            trnRepository.findByPortfolioId(
                portfolio.id,
                tradeDate,
                TrnStatus.SETTLED
            )
        log.trace("trns: ${results.size}, portfolio: ${portfolio.code}, asAt: $tradeDate")
        return trnPostProcessor.postProcess(results)
    }

    /**
     * Find transactions for a portfolio with a specific status.
     */
    fun findByStatus(
        portfolioId: String,
        status: TrnStatus
    ): Collection<Trn> {
        val portfolio = portfolioService.find(portfolioId)
        val results = trnRepository.findByPortfolioIdAndStatus(portfolio.id, status)
        log.trace("trns: ${results.size}, portfolio: ${portfolio.code}, status: $status")
        return trnPostProcessor.postProcess(results)
    }

    /**
     * The settled entries of a cash asset in a portfolio, newest first, each with the cash it
     * moved and the balance it left.
     */
    fun getCashLadder(
        portfolioId: String,
        cashAssetId: String
    ): List<LedgerEntry> {
        val portfolio = portfolioService.find(portfolioId)
        val today = dateUtils.date
        val results =
            trnRepository.findByPortfolioIdAndCashAssetId(
                portfolio.id,
                cashAssetId,
                today,
                TrnStatus.SETTLED
            )
        log.trace("cash ladder: ${results.size} trns for portfolio: ${portfolio.code}, cashAsset: $cashAssetId")
        val trns = LadderOrder.withLegsByTrade(trnPostProcessor.postProcess(results.toList()))
        return AccountLedger(cashAssetId, trns).entries
    }

    /**
     * PROPOSED DEPOSIT / WITHDRAWAL legs for a portfolio as at a date, payslip legs
     * left out (see [TrnRepository.findProposedCashLegs]). Resolves
     * the portfolio for authorisation, then post-processes the legs so the
     * consumer (svc-position earmark) sees the same shape as other finders.
     */
    fun findProposedCash(
        portfolioId: String,
        asAt: LocalDate
    ): Collection<Trn> {
        val portfolio = portfolioService.find(portfolioId)
        return trnPostProcessor.postProcess(
            trnRepository.findProposedCashLegs(portfolio.id, asAt, PayslipLegs.PROVIDER).toList()
        )
    }

    /**
     * Find all transactions for a portfolio that belong to a specific rebalance model.
     */
    fun findByPortfolioAndModel(
        portfolioId: String,
        modelId: String
    ): Collection<Trn> {
        val portfolio = portfolioService.find(portfolioId)
        val results =
            trnRepository.findByPortfolioIdAndModelId(
                portfolio.id,
                modelId,
                TrnStatus.SETTLED
            )
        log.trace("trns: ${results.size}, portfolio: ${portfolio.code}, model: $modelId")
        return trnPostProcessor.postProcess(results.toList())
    }
}