package com.beancounter.marketdata.broker.reconcile

import com.beancounter.common.exception.BusinessException
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.price.PriceService
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.BrokerHoldingPosition
import com.beancounter.marketdata.trn.broker.TrnBrokerService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Compares the holdings a brokerage statement shows with what the caller holds at
 * that broker, and previews the transactions that would bring the two into line.
 * Read-only: it records nothing and creates no asset; a listing Beancounter does not have yet
 * is created when the row is recorded.
 */
@Service
class ReconcileService(
    private val portfolioService: PortfolioService,
    private val systemUserService: SystemUserService,
    private val brokerMatcher: BrokerMatcher,
    private val trnBrokerService: TrnBrokerService,
    private val shownAssetResolver: ShownAssetResolver,
    private val priceService: PriceService
) {
    @Transactional(readOnly = true)
    fun preview(shown: ShownHoldings): ReconcilePreview {
        // A portfolio is checked only when named: the user may create one when recording.
        shown.portfolioId?.let { portfolioService.find(it) }
        if (shown.rows.size > MAX_ROWS) {
            throw BusinessException("A statement holds at most $MAX_ROWS rows, not ${shown.rows.size}")
        }
        shown.rows.forEach(AmountRange::check)
        val match = brokerMatcher.match(shown, systemUserService.getOrThrow())
        val held = match.broker?.let { trnBrokerService.getBrokerHoldings(it.id).holdings }.orEmpty()
        val resolved = shown.rows.map { shownAssetResolver.resolve(it, match.firm, held) }
        val worth =
            shown.recordDate?.let { date ->
                worth(resolved.zip(shown.rows).filter { ShownCost.printed(it.second) == null }.map { it.first }, date)
            }
        val rows = shown.rows.zip(resolved) { row, asset -> previewRow(row, asset, held, worth) }
        return ReconcilePreview(
            globalBroker = match.firm,
            broker = match.broker?.let { MatchedBroker(it.id, it.name, it.accountNumber) },
            rows = rows,
            notShown = notShown(held, rows)
        )
    }

    private fun previewRow(
        row: ShownHolding,
        resolved: ResolvedAsset,
        held: List<BrokerHoldingPosition>,
        worth: Worth?
    ): PreviewRow {
        val assetId = resolved.asset?.id
        val quantity = assetId?.let { id -> held.firstOrNull { it.assetId == id }?.quantity }
        return RowReconciler
            .reconcile(row, resolved.market, resolved.asset, quantity ?: BigDecimal.ZERO, worth)
            .copy(marketSource = resolved.source, listedOn = resolved.listedOn)
    }

    /** What the holdings' assets closed at on [date], or on the last trading day before it. */
    private fun worth(
        resolved: List<ResolvedAsset>,
        date: LocalDate
    ): Worth {
        val assets = resolved.mapNotNull { it.asset?.asset }.distinctBy { it.id }
        val closes =
            priceService
                .getLatestMarketData(assets, date)
                .filterValues { it.priceDate >= date.minusDays(CLOSED_DAYS) }
                .mapValues { (_, price) -> price.close }
        return Worth(closes)
    }

    private fun notShown(
        held: List<BrokerHoldingPosition>,
        rows: List<PreviewRow>
    ): List<HeldNotShown> {
        val shownAssets = rows.mapNotNull { it.assetId }.toSet()
        return held
            .filter { it.quantity.signum() != 0 && it.assetId !in shownAssets }
            .map { HeldNotShown(it.assetId, it.assetCode, it.market, it.quantity) }
    }

    companion object {
        /** More rows than any statement screenshot shows; bounds the asset lookups of one call. */
        const val MAX_ROWS = 500

        /** No market is closed for longer; an older price is not the price on the date. */
        private const val CLOSED_DAYS = 10L
    }
}