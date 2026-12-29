package com.beancounter.marketdata.price.history

import com.beancounter.common.contracts.PricePoint
import com.beancounter.common.contracts.SplitEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

@Suppress("TooManyFunctions")
class SplitAdjusterTest {
    private val date20260101 = LocalDate.parse("2026-01-01")
    private val date20260201 = LocalDate.parse("2026-02-01")
    private val date20260215 = LocalDate.parse("2026-02-15")
    private val date20260301 = LocalDate.parse("2026-03-01")
    private val date20260302 = LocalDate.parse("2026-03-02")
    private val date20260401 = LocalDate.parse("2026-04-01")
    private val date20260402 = LocalDate.parse("2026-04-02")
    private val date20260403 = LocalDate.parse("2026-04-03")
    private val date20260406 = LocalDate.parse("2026-04-06")
    private val date20260407 = LocalDate.parse("2026-04-07")
    private val date20260415 = LocalDate.parse("2026-04-15")
    private val date20260417 = LocalDate.parse("2026-04-17")
    private val date20260420 = LocalDate.parse("2026-04-20")
    private val date20260421 = LocalDate.parse("2026-04-21")
    private val date20260422 = LocalDate.parse("2026-04-22")
    private val date20260423 = LocalDate.parse("2026-04-23")
    private val date20260424 = LocalDate.parse("2026-04-24")

    private fun bd(v: Double) = BigDecimal.valueOf(v)

    private fun point(
        date: LocalDate,
        close: Double,
        split: Double = 1.0,
        previousClose: Double = 0.0,
        source: String = "",
        open: Double = 0.0,
        high: Double = 0.0,
        low: Double = 0.0
    ) = PricePoint(
        priceDate = date,
        close = bd(close),
        open = bd(open),
        high = bd(high),
        low = bd(low),
        previousClose = bd(previousClose),
        split = bd(split),
        source = source
    )

    @Test
    fun `passes through when no splits exist`() {
        val prices = listOf(point(date20260401, 100.0), point(date20260402, 101.0))
        val adjusted = SplitAdjuster.adjust(prices)
        assertThat(adjusted).isEqualTo(prices)
    }

    @Test
    fun `divides pre-split rows by the ex-date factor`() {
        val prices =
            listOf(
                point(date20260403, 5000.0),
                point(date20260406, 200.0, split = 25.0),
                point(date20260407, 205.0)
            )
        val adjusted = SplitAdjuster.adjust(prices)
        assertThat(adjusted[0].close).isEqualByComparingTo(BigDecimal("200"))
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("200"))
        assertThat(adjusted[2].close).isEqualByComparingTo(BigDecimal("205"))
    }

    @Test
    fun `treats consecutive non-1 split rows as one event (VO regression)`() {
        // VO 4:1 split on 2026-04-21. Alpha enricher previously stamped the
        // split on 2026-04-22 too. The adjuster must collapse the duplicate
        // stamp into one ex-date event so pre-event rows are divided once.
        val prices =
            listOf(
                point(date20260420, 308.395),
                point(date20260421, 76.625, split = 4.0),
                point(date20260422, 76.56, split = 4.0),
                point(date20260423, 76.825),
                point(date20260424, 76.71)
            )

        val adjusted = SplitAdjuster.adjust(prices)

        // 308.395 / 4 = 77.09875
        assertThat(adjusted[0].close).isEqualByComparingTo(BigDecimal("77.09875"))
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("76.625"))
        assertThat(adjusted[2].close).isEqualByComparingTo(BigDecimal("76.56"))
        assertThat(adjusted[3].close).isEqualByComparingTo(BigDecimal("76.825"))

        // Sticky neighbour split is normalised back to 1; only the canonical
        // ex-date keeps its non-1 marker.
        assertThat(adjusted[1].split).isEqualByComparingTo(BigDecimal("4"))
        assertThat(adjusted[2].split).isEqualByComparingTo(BigDecimal.ONE)
    }

    @Test
    fun `compounds factors across multiple split events`() {
        val prices =
            listOf(
                point(date20260101, 1000.0),
                point(date20260201, 500.0, split = 2.0),
                point(date20260215, 510.0),
                point(date20260301, 102.0, split = 5.0),
                point(date20260302, 103.0)
            )
        val adjusted = SplitAdjuster.adjust(prices)
        // First row sees both events: 1000 / (2 * 5) = 100
        assertThat(adjusted[0].close).isEqualByComparingTo(BigDecimal("100"))
        // Between events: 500 and 510 see only the 5:1 → /5
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("100"))
        assertThat(adjusted[2].close).isEqualByComparingTo(BigDecimal("102"))
        // Ex-date and after: untouched
        assertThat(adjusted[3].close).isEqualByComparingTo(BigDecimal("102"))
        assertThat(adjusted[4].close).isEqualByComparingTo(BigDecimal("103"))
    }

    @Test
    fun `also adjusts open high low and previousClose`() {
        val preSplit =
            PricePoint(
                priceDate = date20260403,
                close = bd(5000.0),
                open = bd(4900.0),
                high = bd(5100.0),
                low = bd(4800.0),
                previousClose = bd(4950.0)
            )
        val adjusted =
            SplitAdjuster.adjust(
                listOf(preSplit, point(date20260406, 200.0, split = 25.0))
            )
        assertThat(adjusted[0].open).isEqualByComparingTo(BigDecimal("196"))
        assertThat(adjusted[0].high).isEqualByComparingTo(BigDecimal("204"))
        assertThat(adjusted[0].low).isEqualByComparingTo(BigDecimal("192"))
        assertThat(adjusted[0].previousClose).isEqualByComparingTo(BigDecimal("198"))
    }

    @Test
    fun `recomputes change from the rebased close and previousClose on a pre-split row`() {
        val preSplit =
            PricePoint(
                priceDate = date20260403,
                close = bd(5000.0),
                previousClose = bd(4900.0),
                change = bd(100.0),
                changePercent = BigDecimal("0.020408")
            )
        val adjusted =
            SplitAdjuster.adjust(
                listOf(preSplit, point(date20260406, 200.0, split = 25.0))
            )
        assertThat(adjusted[0].change).isEqualByComparingTo(BigDecimal("4"))
        assertThat(adjusted[0].changePercent).isEqualByComparingTo(BigDecimal("0.020408"))
    }

    @Test
    fun `recomputes change on the ex-date row once its raw previousClose is rebased`() {
        // The stored change was taken against the raw pre-split previous close.
        val exDate =
            PricePoint(
                priceDate = date20260406,
                close = bd(200.0),
                previousClose = bd(4900.0),
                change = bd(-4700.0),
                changePercent = BigDecimal("-0.959184"),
                split = bd(25.0)
            )
        val adjusted = SplitAdjuster.adjust(listOf(point(date20260403, 4900.0), exDate))
        assertThat(adjusted[1].previousClose).isEqualByComparingTo(BigDecimal("196"))
        assertThat(adjusted[1].change).isEqualByComparingTo(BigDecimal("4"))
        assertThat(adjusted[1].changePercent).isEqualByComparingTo(BigDecimal("0.020408"))
    }

    @Test
    fun `keeps the stored change on a row the split does not rebase`() {
        val postSplit =
            PricePoint(
                priceDate = date20260407,
                close = bd(205.0),
                previousClose = bd(200.0),
                change = bd(5.0),
                changePercent = BigDecimal("0.025")
            )
        val adjusted =
            SplitAdjuster.adjust(
                listOf(point(date20260403, 5000.0), point(date20260406, 200.0, split = 25.0), postSplit)
            )
        assertThat(adjusted[2]).isSameAs(postSplit)
    }

    @Test
    fun `leaves zero-valued OHLC fields alone`() {
        val prices =
            listOf(
                point(date20260403, close = 5000.0), // open/high/low default 0
                point(date20260406, 200.0, split = 25.0)
            )
        val adjusted = SplitAdjuster.adjust(prices)
        assertThat(adjusted[0].open).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(adjusted[0].high).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(adjusted[0].low).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `empty input returns empty`() {
        assertThat(SplitAdjuster.adjust(emptyList())).isEmpty()
    }

    @Test
    fun `applies external split events when price rows lack the marker`() {
        // Local DB backfilled via TIME_SERIES_DAILY has split=1 across the
        // board even when a split happened. AlphaEventService supplies the
        // ex-date out-of-band so SplitAdjuster can still rebase pre-event
        // rows correctly.
        val prices =
            listOf(
                point(date20260415, 301.91),
                point(date20260417, 307.08),
                point(date20260420, 308.44),
                point(date20260424, 76.73)
            )
        val events =
            listOf(SplitEvent(date20260421, BigDecimal("4")))

        val adjusted = SplitAdjuster.adjust(prices, events)

        // Pre-event rows divided by 4
        assertThat(adjusted[0].close).isEqualByComparingTo(BigDecimal("75.4775"))
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("76.77"))
        assertThat(adjusted[2].close).isEqualByComparingTo(BigDecimal("77.11"))
        // Post-event row untouched
        assertThat(adjusted[3].close).isEqualByComparingTo(BigDecimal("76.73"))
    }

    @Test
    fun `adjusts previousClose on the ex-date row to match the rebased close`() {
        // The ex-date row's previousClose lives on the previous trading day,
        // i.e. one event-step earlier than its own close. Provider rows can
        // store that value either as raw pre-split or already-rebased; in
        // both cases the response must end up internally consistent so the
        // computed change / changePercent line up with the adjusted close.
        val prices =
            listOf(
                point(date20260420, 308.395),
                point(
                    date20260421,
                    close = 76.625,
                    split = 4.0,
                    previousClose = 308.395
                ),
                point(date20260422, 76.56)
            )

        val adjusted = SplitAdjuster.adjust(prices)

        // 308.395 / 4 = 77.09875
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("76.625"))
        assertThat(adjusted[1].previousClose).isEqualByComparingTo(BigDecimal("77.09875"))
    }

    @Test
    fun `does not re-divide previousClose that is already rebased`() {
        // svc-data's enrichWithPreviousClose rebases previousClose on the
        // ex-date row when persisting the daily refresh. SplitAdjuster must
        // recognise that the input is already on the post-split basis and
        // leave it untouched, otherwise it would double-divide and the
        // chart's change / changePercent would diverge from reality.
        val rebasedPreviousClose = 308.395 / 4
        val prices =
            listOf(
                point(
                    date20260421,
                    close = 76.625,
                    split = 4.0,
                    previousClose = rebasedPreviousClose
                )
            )

        val adjusted = SplitAdjuster.adjust(prices)

        assertThat(adjusted[0].previousClose)
            .isEqualByComparingTo(BigDecimal.valueOf(rebasedPreviousClose))
    }

    @Test
    fun `adjusted-source skip applies to close only - OHL still divided`() {
        // EODHD (post-#875) persists `adjusted_close` as MarketData.close but
        // leaves open/high/low on the raw basis — the response has no
        // adjusted_* variants for OHL. Skipping the factor only on close
        // keeps the row on a single basis after rebasement; an over-broad
        // skip would leave a mixed-basis row (adjusted close + raw OHL).
        val prices =
            listOf(
                point(
                    date20260403,
                    close = 100.0,
                    source = "EODHD",
                    open = 400.0,
                    high = 420.0,
                    low = 380.0
                ),
                point(
                    date20260403,
                    close = 5000.0,
                    source = "ALPHA",
                    open = 4900.0,
                    high = 5100.0,
                    low = 4800.0
                ),
                point(date20260407, close = 205.0, source = "ALPHA")
            )
        val events = listOf(SplitEvent(date20260406, BigDecimal("25")))

        val adjusted =
            SplitAdjuster.adjust(prices, events, adjustedSources = setOf("EODHD"))

        // EODHD: close untouched (already adjusted) ...
        assertThat(adjusted[0].close).isEqualByComparingTo(BigDecimal("100"))
        // ... but raw OHL still divided so the row lands on a single basis.
        assertThat(adjusted[0].open).isEqualByComparingTo(BigDecimal("16"))
        assertThat(adjusted[0].high).isEqualByComparingTo(BigDecimal("16.8"))
        assertThat(adjusted[0].low).isEqualByComparingTo(BigDecimal("15.2"))
        // ALPHA raw row pre-split: all fields divided by 25.
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("200"))
        assertThat(adjusted[1].open).isEqualByComparingTo(BigDecimal("196"))
        // ALPHA row on/after split: no events later, no divide.
        assertThat(adjusted[2].close).isEqualByComparingTo(BigDecimal("205"))
    }

    @Test
    fun `should rebase a row an adjusting provider stored before the split`() {
        // EODHD adjusts for the splits it knows of. A row stored on its own day, before the
        // split, is as traded; one back-filled since is already on the new basis.
        val prices =
            listOf(
                point(date20260403.minusDays(1), close = 200.0, source = "EODHD"),
                point(date20260403, close = 5000.0, source = "EODHD"),
                point(date20260406, close = 198.0, source = "EODHD", split = 25.0)
            )

        val adjusted = SplitAdjuster.adjust(prices, adjustedSources = setOf("EODHD"))

        assertThat(adjusted.map { it.close.toDouble() }).containsExactly(200.0, 200.0, 198.0)
    }

    @Test
    fun `should tell by its open whether the last row before a split has had it`() {
        // On the ex-date before that day's price is in, no later close can tell.
        val events = listOf(SplitEvent(date20260406, BigDecimal("25")))

        fun lastClose(stored: Double) =
            SplitAdjuster
                .adjust(
                    listOf(point(date20260403, close = stored, source = "EODHD", open = 4900.0)),
                    events,
                    adjustedSources = setOf("EODHD")
                ).single()
                .close

        assertThat(lastClose(5000.0)).isEqualByComparingTo("200")
        assertThat(lastClose(200.0)).isEqualByComparingTo("200")
    }

    @Test
    fun `should not take a fall between two stored rows for a split still to apply`() {
        // All three are already on the new basis. Traded at 302, 300 and 210 before the split.
        val prices =
            listOf(
                point(date20260403.minusDays(40), close = 151.0, source = "EODHD", open = 302.0),
                point(date20260403.minusDays(39), close = 150.0, source = "EODHD", open = 300.0),
                point(date20260403, close = 105.0, source = "EODHD", open = 210.0),
                point(date20260406, close = 104.0, source = "EODHD", open = 105.0, split = 2.0)
            )

        val adjusted = SplitAdjuster.adjust(prices, adjustedSources = setOf("EODHD"))

        assertThat(adjusted.map { it.close.toDouble() }).containsExactly(151.0, 150.0, 105.0, 104.0)
    }

    @Test
    fun `should tell by the close after it when dividends took a close far from its open`() {
        // Back-filled before the split: traded at 100, adjusted to 65 for the dividends since.
        val prices =
            listOf(
                point(date20260403, close = 65.0, source = "EODHD", open = 100.0),
                point(date20260406, close = 32.5, source = "EODHD", open = 50.0, split = 2.0)
            )

        val adjusted = SplitAdjuster.adjust(prices, adjustedSources = setOf("EODHD"))

        assertThat(adjusted.first().close).isEqualByComparingTo("32.5")
    }

    @Test
    fun `should rebase a row stored between two splits for the later one only`() {
        val first = date20260403.minusDays(10)
        val prices =
            listOf(
                // Back-filled after the first split and before the second.
                point(first.minusDays(1), close = 50.0, source = "EODHD"),
                point(first, close = 51.0, source = "EODHD", split = 2.0),
                point(date20260403, close = 50.0, source = "EODHD"),
                point(date20260406, close = 2.0, source = "EODHD", split = 25.0)
            )

        val adjusted = SplitAdjuster.adjust(prices, adjustedSources = setOf("EODHD"))

        assertThat(adjusted.map { it.close.toDouble() }).containsExactly(2.0, 2.04, 2.0, 2.0)
    }

    @Test
    fun `dedupes external events that already exist on a price row`() {
        val prices =
            listOf(
                point(date20260403, 5000.0),
                point(date20260406, 200.0, split = 25.0),
                point(date20260407, 205.0)
            )
        val events =
            listOf(SplitEvent(date20260406, BigDecimal("25")))

        val adjusted = SplitAdjuster.adjust(prices, events)

        // Same as the no-events case — dedupe avoided a double-divide.
        assertThat(adjusted[0].close).isEqualByComparingTo(BigDecimal("200"))
        assertThat(adjusted[1].close).isEqualByComparingTo(BigDecimal("200"))
        assertThat(adjusted[2].close).isEqualByComparingTo(BigDecimal("205"))
    }

    @Test
    fun `factorAfter ignores a sticky split stamp on the first row of the window`() {
        // The window opens mid-history on a row still carrying an older split's sticky stamp.
        val splits =
            listOf(
                date20260402 to bd(4.0),
                date20260403 to bd(4.0),
                date20260406 to bd(1.0)
            )

        assertThat(SplitAdjuster.factorAfter(splits, date20260401)).isEqualByComparingTo("1")
    }

    @Test
    fun `factorAfter counts a split that has a flat predecessor once`() {
        val splits =
            listOf(
                date20260401 to bd(1.0),
                date20260402 to bd(4.0),
                date20260403 to bd(4.0),
                date20260406 to bd(1.0),
                date20260407 to bd(2.0)
            )

        assertThat(SplitAdjuster.factorAfter(splits, date20260401)).isEqualByComparingTo("8")
        assertThat(SplitAdjuster.factorAfter(splits, date20260402)).isEqualByComparingTo("2")
        assertThat(SplitAdjuster.factorAfter(splits, date20260407)).isEqualByComparingTo("1")
    }
}