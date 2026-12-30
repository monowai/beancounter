package com.beancounter.position.accumulation

import com.beancounter.common.model.Broker
import com.beancounter.common.model.Positions
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils
import com.beancounter.position.Constants
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Tests for broker-wise quantity tracking in positions.
 * Verifies that the `held` map on Position correctly tracks
 * quantities per broker and clears brokers when fully sold.
 */
class BrokerHeldTrackingTest {
    private val behaviours =
        listOf(
            BuyBehaviour(),
            SellBehaviour(),
            SplitBehaviour()
        )
    private val accumulator = Accumulator(TrnBehaviourFactory(behaviours))
    private val asset = AssetUtils.getTestAsset(Constants.US, "TEST")
    private val owner = SystemUser(id = "test-owner", email = "test@test.com")
    private val brokerA = Broker(id = "broker-a", name = "Broker A", owner = owner)
    private val brokerB = Broker(id = "broker-b", name = "Broker B", owner = owner)
    private val hundred = BigDecimal("100")
    private val fifty = BigDecimal("50")
    private val sold = LocalDate.of(2026, 1, 1)

    @Test
    fun `should track broker quantity on buy`() {
        val positions = Positions()
        val buyTrn =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )

        val position = accumulator.accumulate(buyTrn, positions)

        assertThat(position.held).hasSize(1)
        assertThat(position.held["Broker A"]).isEqualByComparingTo(hundred)
    }

    @Test
    fun `should track multiple brokers separately`() {
        val positions = Positions()

        // Buy 100 via Broker A
        val buyTrnA =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        accumulator.accumulate(buyTrnA, positions)

        // Buy 50 via Broker B
        val buyTrnB =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = fifty,
                tradeAmount = BigDecimal("500"),
                broker = brokerB,
                tradeDate = LocalDate.now()
            )
        val position = accumulator.accumulate(buyTrnB, positions)

        assertThat(position.held).hasSize(2)
        assertThat(position.held["Broker A"]).isEqualByComparingTo(hundred)
        assertThat(position.held["Broker B"]).isEqualByComparingTo(fifty)
    }

    @Test
    fun `should reduce broker quantity on sell`() {
        val positions = Positions()

        // Buy 100 via Broker A
        val buyTrn =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        accumulator.accumulate(buyTrn, positions)

        // Sell 50 via Broker A
        val sellTrn =
            Trn(
                asset = asset,
                trnType = TrnType.SELL,
                quantity = fifty,
                tradeAmount = BigDecimal("500"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        val position = accumulator.accumulate(sellTrn, positions)

        assertThat(position.held).hasSize(1)
        assertThat(position.held["Broker A"]).isEqualByComparingTo(fifty)
    }

    @Test
    fun `should remove broker from held when quantity goes to zero`() {
        val positions = Positions()

        // Buy 100 via Broker A
        val buyTrn =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        accumulator.accumulate(buyTrn, positions)

        // Sell all 100 via Broker A
        val sellTrn =
            Trn(
                asset = asset,
                trnType = TrnType.SELL,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        val position = accumulator.accumulate(sellTrn, positions)

        assertThat(position.held).isEmpty()
        assertThat(position.held.containsKey("Broker A")).isFalse()
    }

    @Test
    fun `should split-adjust each broker's held quantity`() {
        val positions = Positions()

        // Buy 100 via Broker A, 50 via Broker B
        accumulator.accumulate(
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.of(2026, 1, 1)
            ),
            positions
        )
        accumulator.accumulate(
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = fifty,
                tradeAmount = BigDecimal("500"),
                broker = brokerB,
                tradeDate = LocalDate.of(2026, 1, 1)
            ),
            positions
        )

        // 2:1 SPLIT — asset-wide, carries no broker.
        val position =
            accumulator.accumulate(
                Trn(
                    asset = asset,
                    trnType = TrnType.SPLIT,
                    quantity = BigDecimal("2"),
                    broker = null,
                    tradeDate = LocalDate.of(2026, 2, 1)
                ),
                positions
            )

        assertThat(position.held["Broker A"]).isEqualByComparingTo("200")
        assertThat(position.held["Broker B"]).isEqualByComparingTo("100")
    }

    @Test
    fun `should remove only sold-out broker when multiple brokers exist`() {
        val positions = Positions()

        // Buy 100 via Broker A
        val buyTrnA =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        accumulator.accumulate(buyTrnA, positions)

        // Buy 50 via Broker B
        val buyTrnB =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = fifty,
                tradeAmount = BigDecimal("500"),
                broker = brokerB,
                tradeDate = LocalDate.now()
            )
        accumulator.accumulate(buyTrnB, positions)

        // Sell all 100 via Broker A
        val sellTrn =
            Trn(
                asset = asset,
                trnType = TrnType.SELL,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.now()
            )
        val position = accumulator.accumulate(sellTrn, positions)

        // Broker A should be removed, Broker B should remain
        assertThat(position.held).hasSize(1)
        assertThat(position.held.containsKey("Broker A")).isFalse()
        assertThat(position.held["Broker B"]).isEqualByComparingTo(fifty)
    }

    @Test
    fun `should not track broker for transactions without broker`() {
        val positions = Positions()

        // Buy without broker
        val buyTrn =
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = null,
                tradeDate = LocalDate.now()
            )
        val position = accumulator.accumulate(buyTrn, positions)

        assertThat(position.held).isEmpty()
    }

    @Test
    fun `should split-adjust held even when the SPLIT carries a broker`() {
        val positions = Positions()

        // Buy 100 via Broker A
        accumulator.accumulate(
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.of(2026, 1, 1)
            ),
            positions
        )

        // 2:1 SPLIT (quantity is the ratio). Even if the row happens to carry a
        // broker, the ratio scales the whole holding.
        val position =
            accumulator.accumulate(
                Trn(
                    asset = asset,
                    trnType = TrnType.SPLIT,
                    quantity = BigDecimal("2"),
                    tradeAmount = BigDecimal.ZERO,
                    broker = brokerA,
                    tradeDate = LocalDate.of(2026, 2, 1)
                ),
                positions
            )

        assertThat(position.held["Broker A"]).isEqualByComparingTo("200")
    }

    @Test
    fun `should keep broker holdings equal to the position across repeated splits`() {
        val positions = Positions()
        accumulator.accumulate(
            Trn(
                asset = asset,
                trnType = TrnType.BUY,
                quantity = hundred,
                tradeAmount = BigDecimal("1000"),
                broker = brokerA,
                tradeDate = LocalDate.of(2026, 1, 1)
            ),
            positions
        )
        listOf("2" to 1, "3" to 2).forEach { (ratio, day) ->
            accumulator.accumulate(
                Trn(
                    asset = asset,
                    trnType = TrnType.SPLIT,
                    quantity = BigDecimal(ratio),
                    tradeDate = LocalDate.of(2026, 2, day)
                ),
                positions
            )
        }
        val position =
            accumulator.accumulate(
                Trn(
                    asset = asset,
                    trnType = TrnType.SELL,
                    quantity = hundred,
                    tradeAmount = BigDecimal("500"),
                    broker = brokerA,
                    tradeDate = LocalDate.of(2026, 3, 1)
                ),
                positions
            )

        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo("500")
        assertThat(position.held["Broker A"]).isEqualByComparingTo("500")
    }

    @Test
    fun `should show units sold at a broker that does not hold them as negative, splits included`() {
        val positions = Positions()
        listOf(
            Trn(trnType = TrnType.BUY, asset = asset, quantity = hundred, broker = brokerA, tradeDate = sold),
            Trn(trnType = TrnType.SELL, asset = asset, quantity = fifty, broker = brokerB, tradeDate = sold),
            Trn(trnType = TrnType.SPLIT, asset = asset, quantity = BigDecimal("2"), tradeDate = sold.plusDays(1))
        ).forEach { accumulator.accumulate(it, positions) }

        val held = positions.getOrThrow(asset).held

        assertThat(held["Broker A"]).isEqualByComparingTo("200")
        assertThat(held["Broker B"]).isEqualByComparingTo("-100")
    }
}