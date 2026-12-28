package com.beancounter.marketdata.price.backfill

import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.price.MarketDataRepo
import com.beancounter.marketdata.providers.MarketDataPriceProvider.Companion.MAX_BACKFILL_YEARS
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Component
import java.time.LocalDate

/** Which days of an asset's price history a backfill has to ask its provider for. */
@Component
class BackfillWindow(
    private val marketDataRepo: MarketDataRepo,
    private val trnRepository: TrnRepository,
    private val maxBackfillYears: Long = MAX_BACKFILL_YEARS,
    private val dateUtils: DateUtils = DateUtils()
) {
    /**
     * Widen the caller's `fromDate` to the earliest SETTLED tradeDate for this
     * asset across every portfolio, then floor at `today - maxBackfillYears`.
     * If the asset has no recorded holdings (yet), keep the caller's date.
     */
    fun anchorFromDate(
        assetId: String,
        fromDate: LocalDate
    ): LocalDate {
        val earliestHeld = trnRepository.findEarliestTradeDateByAssetId(assetId)
        val widened =
            if (earliestHeld != null && earliestHeld.isBefore(fromDate)) earliestHeld else fromDate
        val floor = dateUtils.date.minusYears(maxBackfillYears)
        return if (widened.isBefore(floor)) floor else widened
    }

    /**
     * The date to ask the provider for, or null when the stored series already covers
     * `[fromDate, today]` with no internal hole. Today's price is filled by the live-price
     * path, not the historic backfill, so the tail need not reach today. Weekends and
     * holiday weekends at either edge are routine, so the leading stretch (anchor to first
     * row) and trailing stretch (last row to today) get the same
     * [PriceSeriesGaps.MAX_CALENDAR_GAP_DAYS] tolerance as internal holes.
     *
     * Fetching starts at the first uncovered point — the anchor, the last row before
     * the first hole, or the stale tail — rather than always at the anchor, so a
     * stale benchmark does not re-pull years of rows `PriceService.handle` discards.
     */
    fun uncoveredFrom(
        assetId: String,
        fromDate: LocalDate
    ): LocalDate? {
        val today = dateUtils.date
        val storedDates = marketDataRepo.findPriceDatesByAssetIdBetween(assetId, fromDate, today)
        val opensLate = storedDates.isEmpty() || !PriceSeriesGaps.isRoutineGap(fromDate, storedDates.first())
        return if (opensLate) {
            fromDate
        } else {
            PriceSeriesGaps.firstGapStart(storedDates)
                ?: storedDates.last().takeUnless { PriceSeriesGaps.isRoutineGap(it, today) }
        }
    }
}