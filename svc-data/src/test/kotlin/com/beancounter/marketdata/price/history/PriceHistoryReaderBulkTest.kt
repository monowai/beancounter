package com.beancounter.marketdata.price.history

import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.model.MarketData
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.marketdata.Constants.Companion.AAPL
import com.beancounter.marketdata.Constants.Companion.MSFT
import com.beancounter.marketdata.Constants.Companion.PRIVATE_MARKET
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.price.MarketDataRepo
import com.beancounter.marketdata.providers.EventServiceFacade
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Optional

/**
 * Bulk price retrieval is the hot path for wealth-performance prefetch. The implementation
 * uses a single window query (`findByAssetInAndPriceDateBetween`) and resolves exact +
 * nearest-prior fallback in memory. These tests cover that contract; the prior N+1
 * `findTop1ByAssetAndPriceDateLessThanEqualOrderByPriceDateDesc` path was removed because
 * it caused /api/prices/bulk to time out on the "ALL" wealth chart (incident 2026-05-18).
 */
class PriceHistoryReaderBulkTest {
    private lateinit var priceHistoryReader: PriceHistoryReader
    private lateinit var marketDataRepo: MarketDataRepo
    private val assetFinder = mock(AssetFinder::class.java)
    private val eventServiceFacade = mock(EventServiceFacade::class.java)

    @BeforeEach
    fun setUp() {
        marketDataRepo = mock(MarketDataRepo::class.java)
        priceHistoryReader =
            PriceHistoryReader(
                marketDataRepo,
                assetFinder,
                PriceSplits(marketDataRepo, assetFinder, eventServiceFacade)
            )
    }

    @Test
    fun `getBulkMarketData returns empty map for empty inputs`() {
        val result = priceHistoryReader.getBulkMarketData(emptyList(), emptyList()).data
        assertThat(result).isEmpty()
    }

    @Test
    fun `getBulkMarketData returns exact matches keyed by date`() {
        val date1 = LocalDate.of(2024, 1, 15)
        val date2 = LocalDate.of(2024, 2, 15)
        val assets = listOf(AAPL, MSFT)
        val dates = listOf(date1, date2)

        val md1 = MarketData(asset = AAPL, priceDate = date1, close = BigDecimal("150"))
        val md2 = MarketData(asset = MSFT, priceDate = date1, close = BigDecimal("400"))
        val md3 = MarketData(asset = AAPL, priceDate = date2, close = BigDecimal("155"))
        val md4 = MarketData(asset = MSFT, priceDate = date2, close = BigDecimal("410"))

        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(listOf(md1, md2, md3, md4))

        val result = priceHistoryReader.getBulkMarketData(assets, dates).data

        assertThat(result).hasSize(2)
        assertThat(result["2024-01-15"]).hasSize(2)
        assertThat(result["2024-02-15"]).hasSize(2)
    }

    @Test
    fun `getBulkMarketData falls back to nearest prior price for weekend dates`() {
        val weekend = LocalDate.of(2024, 1, 13) // Saturday
        val friday = LocalDate.of(2024, 1, 12)
        val assets = listOf(AAPL)
        val dates = listOf(weekend)

        // Window query returns Friday's row (within lookback); no Saturday row.
        val fridayMd = MarketData(asset = AAPL, priceDate = friday, close = BigDecimal("148"))
        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(listOf(fridayMd))

        val result = priceHistoryReader.getBulkMarketData(assets, dates).data

        assertThat(result).hasSize(1)
        assertThat(result["2024-01-13"]).hasSize(1)
        assertThat(result["2024-01-13"]!!.first().close).isEqualByComparingTo(BigDecimal("148"))
    }

    @Test
    fun `getBulkMarketData handles mix of exact and fallback prices`() {
        val tradingDay = LocalDate.of(2024, 1, 15)
        val weekend = LocalDate.of(2024, 1, 13)
        val friday = LocalDate.of(2024, 1, 12)
        val assets = listOf(AAPL)
        val dates = listOf(tradingDay, weekend)

        val exactMd = MarketData(asset = AAPL, priceDate = tradingDay, close = BigDecimal("150"))
        val fallbackMd = MarketData(asset = AAPL, priceDate = friday, close = BigDecimal("148"))
        // Window contains both rows; one resolves exact, the other resolves nearest-prior.
        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(listOf(fallbackMd, exactMd))

        val result = priceHistoryReader.getBulkMarketData(assets, dates).data

        assertThat(result).hasSize(2)
        assertThat(result["2024-01-15"]).hasSize(1)
        assertThat(result["2024-01-15"]!!.first().close).isEqualByComparingTo(BigDecimal("150"))
        assertThat(result["2024-01-13"]).hasSize(1)
        assertThat(result["2024-01-13"]!!.first().close).isEqualByComparingTo(BigDecimal("148"))
    }

    @Test
    fun `getBulkMarketData rebases pre-split closes via SplitAdjuster`() {
        // Pre-split AAPL @ $500 should appear in the bulk response as the post-split
        // basis ($125) once a known 4-for-1 ex-date sits later in the window. Without
        // this, wealth/TWR charts span split dates with raw pre-split closes and show
        // an N× drop on the ex-date that never recovers.
        val preSplit = LocalDate.of(2020, 8, 28)
        val exDate = LocalDate.of(2020, 8, 31)
        val postSplit = LocalDate.of(2020, 9, 1)
        val assets = listOf(AAPL)
        val dates = listOf(preSplit, exDate, postSplit)

        val pre = MarketData(asset = AAPL, priceDate = preSplit, close = BigDecimal("500.00"))
        val ex =
            MarketData(asset = AAPL, priceDate = exDate, close = BigDecimal("125.00")).apply {
                split = BigDecimal("4")
            }
        val post = MarketData(asset = AAPL, priceDate = postSplit, close = BigDecimal("130.00"))

        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(listOf(pre, ex, post))

        val result = priceHistoryReader.getBulkMarketData(assets, dates).data

        assertThat(result["2020-08-28"]!!.first().close)
            .isEqualByComparingTo(BigDecimal("125.00"))
        assertThat(result["2020-08-31"]!!.first().close)
            .isEqualByComparingTo(BigDecimal("125.00"))
        assertThat(result["2020-09-01"]!!.first().close)
            .isEqualByComparingTo(BigDecimal("130.00"))
    }

    @Test
    fun `should carry the rebased change on a bulk pre-split row`() {
        val preSplit = LocalDate.of(2020, 8, 28)
        val exDate = LocalDate.of(2020, 8, 31)
        val pre =
            MarketData(asset = AAPL, priceDate = preSplit, close = BigDecimal("500.00")).apply {
                previousClose = BigDecimal("480.00")
                change = BigDecimal("20.00")
                changePercent = BigDecimal("0.041667")
            }
        val ex =
            MarketData(asset = AAPL, priceDate = exDate, close = BigDecimal("125.00")).apply {
                split = BigDecimal("4")
            }
        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(listOf(AAPL)), any(), any()))
            .thenReturn(listOf(pre, ex))

        val result = priceHistoryReader.getBulkMarketData(listOf(AAPL), listOf(preSplit, exDate)).data

        val rebased = result["2020-08-28"]!!.first()
        assertThat(rebased.previousClose).isEqualByComparingTo(BigDecimal("120.00"))
        assertThat(rebased.change).isEqualByComparingTo(BigDecimal("5.00"))
        assertThat(rebased.changePercent).isEqualByComparingTo(BigDecimal("0.041667"))
    }

    @Test
    fun `should rebase bulk prices from stored split rows without calling the event provider`() {
        // The bulk read is DB-only. Asking the provider for split events per asset made a
        // cold wealth page fire two EODHD calls per asset inside this transaction and
        // stall past svc-position's 60s read timeout (kauri, 2026-10-03).
        val preSplit = LocalDate.of(2020, 8, 28)
        val exDate = LocalDate.of(2020, 8, 31)
        val pre = MarketData(asset = AAPL, priceDate = preSplit, close = BigDecimal("500.00"))
        val ex =
            MarketData(asset = AAPL, priceDate = exDate, close = BigDecimal("125.00")).apply {
                split = BigDecimal("4")
            }
        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(listOf(AAPL)), any(), any()))
            .thenReturn(listOf(pre, ex))

        val result = priceHistoryReader.getBulkMarketData(listOf(AAPL), listOf(preSplit, exDate)).data

        assertThat(result["2020-08-28"]!!.first().close).isEqualByComparingTo(BigDecimal("125.00"))
        verifyNoInteractions(eventServiceFacade)
    }

    @Test
    fun `getBulkMarketData returns empty list for date with no data in window`() {
        val date = LocalDate.of(2024, 1, 1)
        val assets = listOf(AAPL)

        // Window query returns nothing — no exact and no prior available.
        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(emptyList())

        val result = priceHistoryReader.getBulkMarketData(assets, listOf(date)).data

        assertThat(result).hasSize(1)
        assertThat(result["2024-01-01"]).isEmpty()
    }

    @Test
    fun `bulk prices include private asset latest price when row predates lookback window`() {
        // PRIVATE-market assets (real estate, art, etc) get a single user-entered price
        // that can sit months old. The windowed load only reaches back
        // FALLBACK_LOOKBACK_DAYS, so such rows are otherwise invisible to the bulk
        // response and svc-position falls back to purchase-cost averaging (#1045 gap).
        val privateAsset = getTestAsset(PRIVATE_MARKET, "REALESTATE")
        val requestDate1 = LocalDate.of(2024, 1, 15)
        val requestDate2 = LocalDate.of(2024, 2, 15)
        val assets = listOf(privateAsset)
        val dates = listOf(requestDate1, requestDate2)

        // Row predates the window start (requestDate1 - FALLBACK_LOOKBACK_DAYS) by months.
        val oldPriceDate = requestDate1.minusMonths(5)
        val oldPrice =
            MarketData(asset = privateAsset, priceDate = oldPriceDate, close = BigDecimal("500000"))

        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(emptyList())
        whenever(
            marketDataRepo.findTop1ByAssetAndPriceDateLessThanEqualOrderByPriceDateDesc(
                eq(privateAsset),
                eq(requestDate2)
            )
        ).thenReturn(Optional.of(oldPrice))

        val result = priceHistoryReader.getBulkMarketData(assets, dates).data

        assertThat(result["2024-01-15"]).hasSize(1)
        assertThat(result["2024-01-15"]!!.first().close).isEqualByComparingTo(BigDecimal("500000"))
        assertThat(result["2024-02-15"]).hasSize(1)
        assertThat(result["2024-02-15"]!!.first().close).isEqualByComparingTo(BigDecimal("500000"))
    }

    @Test
    fun `bulk prices leave non-private asset absent when its only row predates lookback window`() {
        // Behaviour for listed-market assets is unchanged: an out-of-window row with no
        // top-up path simply leaves the asset absent from the bulk response.
        val requestDate = LocalDate.of(2024, 1, 15)
        val assets = listOf(AAPL)

        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(eq(assets), any(), any()))
            .thenReturn(emptyList())

        val result = priceHistoryReader.getBulkMarketData(assets, listOf(requestDate)).data

        assertThat(result["2024-01-15"]).isEmpty()
        verify(
            marketDataRepo,
            org.mockito.kotlin.never()
        ).findTop1ByAssetAndPriceDateLessThanEqualOrderByPriceDateDesc(any(), any())
    }

    private val beforeSplit = LocalDate.of(2020, 8, 28)
    private val exDate = LocalDate.of(2020, 8, 31)
    private val afterSplit = LocalDate.of(2020, 9, 1)

    private fun given(vararg rows: MarketData) {
        whenever(marketDataRepo.findByAssetInAndPriceDateBetween(any(), any(), any())).thenReturn(rows.toList())
    }

    @Test
    fun `should say how many of today's shares one share was before a split`() {
        given(
            MarketData(asset = AAPL, priceDate = beforeSplit, close = BigDecimal("500.00")),
            MarketData(asset = AAPL, priceDate = afterSplit, close = BigDecimal("130.00")).apply {
                split = BigDecimal("4")
            },
            MarketData(asset = MSFT, priceDate = beforeSplit, close = BigDecimal("400"))
        )

        val factors =
            priceHistoryReader.getBulkMarketData(listOf(AAPL, MSFT), listOf(beforeSplit, afterSplit)).splitFactors

        // The close of 125 is for one of today's shares; one held then is four of them.
        assertThat(factors).containsOnlyKeys(beforeSplit.toString())
        assertThat(factors.getValue(beforeSplit.toString())).containsOnlyKeys(AAPL.id)
        assertThat(factors.getValue(beforeSplit.toString()).getValue(AAPL.id)).isEqualByComparingTo("4")
    }

    @Test
    fun `should use a split the caller knows of when no stored row carries it`() {
        given(
            MarketData(asset = AAPL, priceDate = beforeSplit, close = BigDecimal("500.00")),
            MarketData(asset = AAPL, priceDate = exDate, close = BigDecimal("125.00"))
        )

        val prices =
            priceHistoryReader.getBulkMarketData(
                listOf(AAPL),
                listOf(beforeSplit),
                mapOf(AAPL.id to listOf(SplitEvent(exDate, BigDecimal("4"))))
            )

        val before = beforeSplit.toString()
        assertThat(
            prices.data
                .getValue(before)
                .single()
                .close
        ).isEqualByComparingTo("125")
        assertThat(prices.splitFactors.getValue(before).getValue(AAPL.id)).isEqualByComparingTo("4")
    }

    @Test
    fun `should apply a split once when the caller dates it a day after the stored row`() {
        given(
            MarketData(asset = AAPL, priceDate = beforeSplit, close = BigDecimal("500.00")),
            MarketData(asset = AAPL, priceDate = exDate, close = BigDecimal("125.00")).apply {
                split = BigDecimal("4")
            }
        )

        val prices =
            priceHistoryReader.getBulkMarketData(
                listOf(AAPL),
                listOf(beforeSplit),
                mapOf(AAPL.id to listOf(SplitEvent(afterSplit, BigDecimal("4"))))
            )

        val before = beforeSplit.toString()
        assertThat(
            prices.data
                .getValue(before)
                .single()
                .close
        ).isEqualByComparingTo("125")
        assertThat(prices.splitFactors.getValue(before).getValue(AAPL.id)).isEqualByComparingTo("4")
    }

    @Test
    fun `should put a private asset's price from before the window on the latest share basis`() {
        val privateAsset = getTestAsset(PRIVATE_MARKET, "UNLISTED")
        given()
        whenever(marketDataRepo.findTop1ByAssetAndPriceDateLessThanEqualOrderByPriceDateDesc(any(), any()))
            .thenReturn(
                Optional.of(
                    MarketData(
                        asset = privateAsset,
                        priceDate = beforeSplit.minusMonths(5),
                        close = BigDecimal("500")
                    )
                )
            )

        val prices =
            priceHistoryReader.getBulkMarketData(
                listOf(privateAsset),
                listOf(beforeSplit, afterSplit),
                mapOf(privateAsset.id to listOf(SplitEvent(exDate, BigDecimal("4"))))
            )

        assertThat(prices.data.values.flatten()).hasSize(2).allSatisfy {
            assertThat(it.close).isEqualByComparingTo("125")
        }
        assertThat(prices.splitFactors).containsOnlyKeys(beforeSplit.toString())
        assertThat(prices.splitFactors.getValue(beforeSplit.toString()).getValue(privateAsset.id))
            .isEqualByComparingTo("4")
    }
}