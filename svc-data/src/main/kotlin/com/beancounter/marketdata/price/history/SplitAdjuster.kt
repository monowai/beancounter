package com.beancounter.marketdata.price.history

import com.beancounter.common.contracts.PricePoint
import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.model.MarketData
import com.beancounter.marketdata.price.DayChange
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit.DAYS
import kotlin.math.abs
import kotlin.math.ln

/**
 * Rebases a chronological list of [PricePoint]s onto the most recent
 * post-split share basis.
 *
 * Two sources of split metadata are honoured:
 *  1. The `split` column on individual price rows (set by the price-refresh
 *     enricher when a Global Quote lands on the ex-date).
 *  2. An explicit list of [SplitEvent]s. This covers the case where the
 *     historical backfill never captured a split (Alpha Vantage's
 *     TIME_SERIES_DAILY does not carry split coefficients), so the database
 *     has nothing but raw pre-split closes for the days leading up to a
 *     known corporate action.
 *
 * Algorithm:
 *  - Build a unified set of ex-dates from the column transitions
 *    (split=1 → split!=1 collapses sticky stamps so each event counts once)
 *    and any externally-supplied events.
 *  - For each price row, divide every OHLC + previousClose value by the
 *    product of every event factor whose date strictly follows the row.
 *  - A source that ships an adjusted close is divided only as far as the row still needs; see
 *    [adjustedSourceFactor].
 *  - Normalise the `split` column on the response so only the canonical
 *    ex-date row carries a non-1 marker — sticky neighbours go back to 1
 *    and rows without an ex-date stamp keep 1.
 */
object SplitAdjuster {
    internal const val SCALE = 6
    private val ROUNDING = RoundingMode.HALF_UP
    private const val SAME_SPLIT_DAYS = 7L

    /** A price ratio of 1.4, as a [distance]: more than a listed share moves in an ordinary day. */
    private val CLEAR_SPLIT = distance(BigDecimal("1.4"), BigDecimal.ONE)

    /** A price ratio of 1.1, as a [distance]: a close this near its own open was not adjusted away from it. */
    private val CLOSE_TO_OPEN = distance(BigDecimal("1.1"), BigDecimal.ONE)

    fun adjust(
        prices: List<PricePoint>,
        events: List<SplitEvent> = emptyList(),
        adjustedSources: Set<String> = emptySet()
    ): List<PricePoint> = adjust(prices, splitEvents(prices, events), adjustedSources)

    /** [adjust] by the splits [splitEvents] found for [prices]. */
    fun adjust(
        prices: List<PricePoint>,
        splits: Map<LocalDate, BigDecimal>,
        adjustedSources: Set<String>
    ): List<PricePoint> {
        if (splits.isEmpty()) return prices

        val closeFactors = closeFactors(prices, splits, adjustedSources)

        return prices.mapIndexed { index, p ->
            val factor = factorAfter(splits, p.priceDate)
            // `shipsAdjustedClose()` providers (e.g. EODHD post-#875) persist
            // `MarketData.close = adjusted_close` but leave `open/high/low` on
            // the raw basis (the EODHD response carries no adjusted variants
            // of those fields). `close` has a factor of its own so the
            // adjusted figure isn't divided again; keep dividing `open/high/
            // low/previousClose` so the row lands fully on one basis.
            val closeFactor = closeFactors[index]
            val canonicalSplit = splits[p.priceDate] ?: BigDecimal.ONE
            // previousClose on the ex-date row lives on the previous trading
            // day. Some upstream paths leave it raw pre-split (so it needs
            // dividing by canonicalSplit to land on the rebased basis); others
            // (svc-data's enrichWithPreviousClose) already rebase it. We
            // distinguish by magnitude: if it sits at roughly the raw
            // pre-split level (≥ half of close × canonicalSplit) treat it as
            // raw, otherwise leave it alone.
            val previousCloseFactor =
                resolvePreviousCloseFactor(p, factor, canonicalSplit)
            val noRebase =
                listOf(factor, closeFactor, previousCloseFactor)
                    .all { it.compareTo(BigDecimal.ONE) == 0 }
            if (noRebase && canonicalSplit == p.split) {
                p
            } else {
                withChange(
                    p.copy(
                        close = divideIfPositive(p.close, closeFactor),
                        open = divideIfPositive(p.open, factor),
                        high = divideIfPositive(p.high, factor),
                        low = divideIfPositive(p.low, factor),
                        previousClose = divideIfPositive(p.previousClose, previousCloseFactor),
                        split = canonicalSplit
                    )
                )
            }
        }
    }

    /**
     * Cumulative split factor for every split with an ex-date strictly after [after], from a
     * chronological `(priceDate, split)` series, using the same transition rule as [adjust].
     * Divide a price observed on [after] by it to put the price on the latest share basis.
     *
     * Unlike [adjust], the first row is never read as an event: a window cut from the middle
     * of history may open on a sticky stamp whose real ex-date lies before it, and there is no
     * real predecessor to tell the two apart. Callers lead the series with the nearest row
     * before the window so a genuine ex-date inside it has a predecessor.
     */
    fun factorAfter(
        splits: List<Pair<LocalDate, BigDecimal>>,
        after: LocalDate
    ): BigDecimal =
        transitions(splits, firstRowIsEvent = false)
            .let { factorAfter(it, after) }

    /** The product of every split in [events], by ex-date, strictly after [after]. */
    fun factorAfter(
        events: Map<LocalDate, BigDecimal>,
        after: LocalDate
    ): BigDecimal =
        events
            .filterKeys { it.isAfter(after) }
            .values
            .fold(BigDecimal.ONE, BigDecimal::multiply)

    /**
     * What each row's close must be divided by to reach the latest basis: every later split,
     * or for a source in [adjustedSources] only those its stored close has not had.
     */
    private fun closeFactors(
        prices: List<PricePoint>,
        events: Map<LocalDate, BigDecimal>,
        adjustedSources: Set<String>
    ): List<BigDecimal> {
        val factors = MutableList(prices.size) { BigDecimal.ONE }
        var nextClose: BigDecimal? = null
        for (i in prices.indices.reversed()) {
            val p = prices[i]
            factors[i] =
                if (p.source in adjustedSources) {
                    adjustedSourceFactor(p, events, nextClose)
                } else {
                    factorAfter(events, p.priceDate)
                }
            if (p.close.signum() > 0) nextClose = divideIfPositive(p.close, factors[i])
        }
        return factors
    }

    /**
     * A provider adjusts for the splits it knew of when the row was stored, and a stored row is
     * never rewritten: one stored on its own day is as traded, one back-filled after a split is
     * already past it. Its own open tells which, being stored as traded: the splits still to apply
     * are those that bring the close to it. Dividends the provider adjusted for as well can take the
     * close further from it than a day's trading does ([CLOSE_TO_OPEN]). Then, or without an open,
     * they are those that bring it nearest [nextClose], the rebased close after it. A split too small
     * to tell from a day's trading ([CLEAR_SPLIT]) is taken as already applied.
     */
    private fun adjustedSourceFactor(
        p: PricePoint,
        events: Map<LocalDate, BigDecimal>,
        nextClose: BigDecimal?
    ): BigDecimal {
        if (p.close.signum() <= 0) return BigDecimal.ONE
        val stillToApply = events.filterKeys { it.isAfter(p.priceDate) }.toSortedMap(reverseOrder()).values
        val candidates =
            stillToApply
                .runningFold(BigDecimal.ONE, BigDecimal::multiply)
                .filter { it.compareTo(BigDecimal.ONE) == 0 || distance(it, BigDecimal.ONE) >= CLEAR_SPLIT }

        fun nearest(rebased: BigDecimal?): Pair<BigDecimal, Double>? =
            rebased
                ?.takeIf { it.signum() > 0 }
                ?.let { near -> candidates.map { it to distance(p.close, near.multiply(it)) }.minBy { it.second } }

        val byOpen = nearest(divideIfPositive(p.open, factorAfter(events, p.priceDate)))
        val best = byOpen?.takeIf { it.second <= CLOSE_TO_OPEN } ?: nearest(nextClose) ?: byOpen
        return best?.first ?: BigDecimal.ONE
    }

    /**
     * Rebases an ex-date row onto the post-split basis when its close looks unadjusted: more
     * than twice the post-split level implied by the raw [previousClose]. Mutates [marketData]
     * in place. [split] must be positive; the caller passes it only on a split ex-date.
     */
    fun rebaseUnadjustedOhlc(
        marketData: MarketData,
        previousClose: BigDecimal,
        split: BigDecimal
    ) {
        val closeLooksUnadjusted =
            previousClose.signum() > 0 &&
                marketData.close > previousClose.divide(split, SCALE, ROUNDING).multiply(BigDecimal.TWO)
        if (closeLooksUnadjusted) {
            marketData.close = divideIfPositive(marketData.close, split)
            marketData.open = divideIfPositive(marketData.open, split)
            marketData.high = divideIfPositive(marketData.high, split)
            marketData.low = divideIfPositive(marketData.low, split)
        }
    }

    /**
     * Unified ex-date -> factor map: `split` column transitions plus explicit [events]. An event
     * repeating a stamped factor within [SAME_SPLIT_DAYS] is that split dated differently.
     */
    fun splitEvents(
        prices: List<PricePoint>,
        events: List<SplitEvent>
    ): Map<LocalDate, BigDecimal> {
        val stamped = transitions(prices.map { it.priceDate to it.split }, firstRowIsEvent = true)
        val merged = stamped.toMutableMap()
        for (ev in events) {
            val isSplit = ev.factor.compareTo(BigDecimal.ONE) != 0 && ev.factor.signum() > 0
            val alreadyStamped =
                stamped.any { (date, factor) ->
                    factor.compareTo(ev.factor) == 0 && abs(DAYS.between(date, ev.date)) <= SAME_SPLIT_DAYS
                }
            if (isSplit && !alreadyStamped) {
                merged[ev.date] = ev.factor
            }
        }
        return merged
    }

    /**
     * `split` column transitions (split=1 -> split!=1, so sticky stamps count once) in a
     * chronological series. [firstRowIsEvent] treats the first row as having a flat
     * predecessor, which is what [adjust] has always done.
     */
    private fun transitions(
        splits: List<Pair<LocalDate, BigDecimal>>,
        firstRowIsEvent: Boolean
    ): Map<LocalDate, BigDecimal> {
        val found = mutableMapOf<LocalDate, BigDecimal>()
        for (i in splits.indices) {
            if (i == 0 && !firstRowIsEvent) continue
            val (date, cur) = splits[i]
            val prev = if (i > 0) splits[i - 1].second else BigDecimal.ONE
            val curIsSplit = cur.compareTo(BigDecimal.ONE) != 0 && cur.signum() > 0
            val prevIsFlat = prev.compareTo(BigDecimal.ONE) == 0
            if (curIsSplit && prevIsFlat) {
                found.putIfAbsent(date, cur)
            }
        }
        return found
    }

    private fun resolvePreviousCloseFactor(
        p: PricePoint,
        factor: BigDecimal,
        canonicalSplit: BigDecimal
    ): BigDecimal {
        if (canonicalSplit.compareTo(BigDecimal.ONE) == 0) {
            return factor
        }
        if (p.previousClose.signum() == 0 || p.close.signum() == 0) {
            return factor
        }
        val rawTarget = p.close.multiply(canonicalSplit)
        val halfRawTarget = rawTarget.divide(BigDecimal("2"), SCALE, ROUNDING)
        return if (p.previousClose.compareTo(halfRawTarget) >= 0) {
            factor.multiply(canonicalSplit)
        } else {
            factor
        }
    }
}

/** How far apart two prices are as a ratio, whichever is larger. */
private fun distance(
    a: BigDecimal,
    b: BigDecimal
): Double = abs(ln(a.toDouble() / b.toDouble()))

/**
 * The day's change from a rebased row's own close and previousClose. The stored change was
 * taken on the raw basis, so it no longer agrees with the rebased pair. A row with no
 * previousClose keeps its stored change: there is nothing to measure from.
 */
private fun withChange(p: PricePoint): PricePoint {
    if (p.previousClose.signum() <= 0) return p
    val change = p.close.subtract(p.previousClose)
    return p.copy(
        change = change,
        changePercent = DayChange.changePercent(change, p.previousClose)
    )
}

private fun divideIfPositive(
    value: BigDecimal,
    factor: BigDecimal
): BigDecimal =
    if (factor.compareTo(BigDecimal.ONE) == 0 || value.signum() == 0) {
        value
    } else {
        value.divide(factor, SplitAdjuster.SCALE, RoundingMode.HALF_UP)
    }