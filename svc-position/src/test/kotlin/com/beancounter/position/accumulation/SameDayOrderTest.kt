package com.beancounter.position.accumulation

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.PositionRequest
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants
import com.beancounter.position.Constants.Companion.TEST
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.holdings.PositionService
import com.beancounter.position.performance.HistoricalPrices
import com.beancounter.position.performance.SnapshotReplayer
import com.beancounter.position.performance.TwrBoundary
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A trn has a trade date and no time of day. However they were stored, trns of one trade date
 * accumulate in the order the market applies them. A split takes effect before the open of its
 * ex-date, so that day's trades are already in new shares, and a dividend is owed to whoever held
 * the shares before that day's purchases.
 */
@SpringBootTest(classes = [Accumulator::class, PositionService::class])
class SameDayOrderTest {
    @MockitoBean
    private lateinit var holdingRates: HoldingRates

    @Autowired
    private lateinit var positionService: PositionService

    @Autowired
    private lateinit var accumulator: Accumulator

    private val asset = Asset("TEST", market = Constants.US)
    private val portfolio = Portfolio(TEST, currency = USD, base = USD)
    private val day = LocalDate.of(2024, 3, 4)

    private fun trn(
        trnType: TrnType,
        quantity: String,
        tradeDate: LocalDate = day,
        of: Asset = asset
    ) = Trn(
        asset = of,
        trnType = trnType,
        quantity = BigDecimal(quantity),
        tradeAmount = BigDecimal(quantity),
        tradeDate = tradeDate,
        tradeCurrency = USD,
        portfolio = portfolio
    )

    @Test
    fun `should accumulate a sale stored before the same day's purchase`() {
        val sell = trn(TrnType.SELL, "10")
        val buy = trn(TrnType.BUY, "10")

        val positions = positionService.build(portfolio, PositionRequest(portfolio.id, listOf(sell, buy))).data

        assertThat(positions.getOrCreate(asset).quantityValues.getTotal()).isEqualByComparingTo("0")
    }

    @Test
    fun `should replay performance over a sale stored before the same day's purchase`() {
        val boundary = TwrBoundary()
        val stored = listOf(trn(TrnType.SELL, "10"), trn(TrnType.BUY, "10"))

        val snapshots =
            SnapshotReplayer(accumulator, boundary)
                .replay(portfolio, stored, listOf(day), HistoricalPrices(BulkPriceResponse(), emptyMap(), boundary))

        assertThat(snapshots.single().marketValue).isEqualByComparingTo("0")
    }

    @Test
    fun `should not split shares bought on the split's own day`() {
        val held = trn(TrnType.BUY, "10", day.minusDays(1))
        val buy = trn(TrnType.BUY, "10")
        val split = trn(TrnType.SPLIT, "10")

        val positions = positionService.build(portfolio, PositionRequest(portfolio.id, listOf(held, buy, split))).data

        assertThat(positions.getOrCreate(asset).quantityValues.getTotal()).isEqualByComparingTo("110")
    }

    @Test
    fun `should sell on the split's own day in new shares`() {
        val sell = trn(TrnType.SELL, "30")
        val split = trn(TrnType.SPLIT, "2")
        val buy = trn(TrnType.BUY, "10")
        val held = trn(TrnType.BUY, "10", day.minusDays(1))

        val positions =
            positionService.build(portfolio, PositionRequest(portfolio.id, listOf(held, sell, split, buy))).data

        assertThat(positions.getOrCreate(asset).quantityValues.getTotal()).isEqualByComparingTo("0")
    }

    @Test
    fun `should order one day as split, dividends and income, purchases, cost, disposals, the rest, then balance`() {
        val stored =
            listOf(
                TrnType.BALANCE,
                TrnType.INCOME,
                TrnType.SELL,
                TrnType.COST_ADJUST,
                TrnType.ADD,
                TrnType.REDUCE,
                TrnType.DIVI,
                TrnType.BUY,
                TrnType.SPLIT
            ).map { trn(it, "1") }

        assertThat(AccumulationOrder.of(stored).map { it.trn.trnType }).containsExactly(
            TrnType.SPLIT,
            TrnType.INCOME,
            TrnType.DIVI,
            TrnType.ADD,
            TrnType.BUY,
            TrnType.COST_ADJUST,
            TrnType.SELL,
            TrnType.REDUCE,
            TrnType.BALANCE
        )
    }

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["DIVI", "INCOME"])
    fun `should count what a sold-out holding earned on the day of a rebuy for that holding`(earned: TrnType) {
        val bought = trn(TrnType.BUY, "10", day.minusDays(30))
        val sold = trn(TrnType.SELL, "10", day.minusDays(5))
        val stored = listOf(bought, sold, trn(TrnType.BUY, "20"), trn(earned, "3"))

        val position =
            positionService.build(portfolio, PositionRequest(portfolio.id, stored)).data.getOrCreate(asset)

        assertThat(position.periodicCashFlows.cashFlows.map { it.amount }).containsExactly(-20.0)
        assertThat(position.periodicCashFlows.closedCycles.map { it.amount }).containsExactly(-10.0, 10.0, 3.0)
    }

    @Test
    fun `should leave trade dates in order and never move a sale before an earlier day's trn`() {
        val earlierSell = trn(TrnType.SELL, "1", day.minusDays(1))
        val buy = trn(TrnType.BUY, "1")
        val laterBuy = trn(TrnType.BUY, "1", day.plusDays(1))
        val stored = listOf(earlierSell, buy, laterBuy)

        assertThat(AccumulationOrder.of(stored).map { it.trn }).containsExactlyElementsOf(stored)
    }
}