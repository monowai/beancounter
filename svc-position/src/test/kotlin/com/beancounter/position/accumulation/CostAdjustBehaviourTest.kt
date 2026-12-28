package com.beancounter.position.accumulation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.PortfolioUtils.Companion.getPortfolio
import com.beancounter.position.Constants.Companion.NASDAQ
import com.beancounter.position.Constants.Companion.hundred
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Tests for CostAdjustBehaviour - adjusts cost basis without changing quantity or cash.
 */
class CostAdjustBehaviourTest {
    private val costAdjustBehaviour = CostAdjustBehaviour()
    private val buyBehaviour = BuyBehaviour()

    private fun createPortfolio(): Portfolio = getPortfolio()

    private fun createAsset(code: String) =
        Asset(
            id = code,
            code = code,
            name = code,
            market = NASDAQ
        )

    @Test
    fun `cost adjust increases cost basis`() {
        val asset = createAsset("TEST")
        val portfolio = createPortfolio()
        val positions = Positions(portfolio)

        // First, buy 10 shares at $100 = $1000 cost basis
        val buyTrn =
            Trn(
                trnType = TrnType.BUY,
                asset = asset,
                quantity = BigDecimal.TEN,
                tradeAmount = BigDecimal("1000"),
                price = hundred,
                tradeCurrency = portfolio.currency,
                portfolio = portfolio
            )
        val position = Position(asset, portfolio)
        positions.add(position)
        buyBehaviour.accumulate(buyTrn, positions, position)

        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo(BigDecimal.TEN)
        assertThat(position.getMoneyValues(Position.In.TRADE).costBasis)
            .isEqualByComparingTo(BigDecimal("1000"))

        // Now adjust cost basis up by $200 (e.g., wash sale adjustment)
        val adjustTrn =
            Trn(
                trnType = TrnType.COST_ADJUST,
                asset = asset,
                quantity = BigDecimal.ZERO,
                tradeAmount = BigDecimal("200"),
                tradeCurrency = portfolio.currency,
                portfolio = portfolio
            )
        costAdjustBehaviour.accumulate(adjustTrn, positions, position)

        // Quantity unchanged, cost basis increased
        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo(BigDecimal.TEN)
        assertThat(position.getMoneyValues(Position.In.TRADE).costBasis)
            .isEqualByComparingTo(BigDecimal("1200"))
        assertThat(position.getMoneyValues(Position.In.TRADE).averageCost)
            .isEqualByComparingTo(BigDecimal("120"))
    }

    @Test
    fun `cost adjust decreases cost basis for return of capital`() {
        val asset = createAsset("TEST")
        val portfolio = createPortfolio()
        val positions = Positions(portfolio)

        // Buy 10 shares at $100 = $1000 cost basis
        val buyTrn =
            Trn(
                trnType = TrnType.BUY,
                asset = asset,
                quantity = BigDecimal.TEN,
                tradeAmount = BigDecimal("1000"),
                price = hundred,
                tradeCurrency = portfolio.currency,
                portfolio = portfolio
            )
        val position = Position(asset, portfolio)
        positions.add(position)
        buyBehaviour.accumulate(buyTrn, positions, position)

        // Return of capital reduces cost basis by $150
        val adjustTrn =
            Trn(
                trnType = TrnType.COST_ADJUST,
                asset = asset,
                quantity = BigDecimal.ZERO,
                tradeAmount = BigDecimal("-150"),
                tradeCurrency = portfolio.currency,
                portfolio = portfolio
            )
        costAdjustBehaviour.accumulate(adjustTrn, positions, position)

        // Quantity unchanged, cost basis decreased
        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo(BigDecimal.TEN)
        assertThat(position.getMoneyValues(Position.In.TRADE).costBasis)
            .isEqualByComparingTo(BigDecimal("850"))
        assertThat(position.getMoneyValues(Position.In.TRADE).averageCost)
            .isEqualByComparingTo(BigDecimal("85"))
    }

    @Test
    fun `cost adjust with nothing left to carry it is realised at once`() {
        val asset = createAsset("TEST")
        val positions = Positions(createPortfolio())
        val position = positions.add(Position(asset, positions.portfolio))
        buyBehaviour.accumulate(trn(asset, positions, TrnType.BUY, "10", "1000"), positions, position)
        SellBehaviour().accumulate(trn(asset, positions, TrnType.SELL, "10", "1100"), positions, position)

        costAdjustBehaviour.accumulate(trn(asset, positions, TrnType.COST_ADJUST, "0", "800"), positions, position)

        assertThat(position.moneyValues.values).allSatisfy {
            assertThat(it.realisedGain).isEqualByComparingTo("-700")
            assertThat(it.costBasis).isEqualByComparingTo("0")
            assertThat(it.averageCost).isEqualByComparingTo("0")
        }
    }

    @Test
    fun `should realise the capital returned beyond what is held cost`() {
        val asset = createAsset("TEST")
        val positions = Positions(createPortfolio())
        val position = positions.add(Position(asset, positions.portfolio))
        buyBehaviour.accumulate(trn(asset, positions, TrnType.BUY, "10", "1000"), positions, position)

        costAdjustBehaviour.accumulate(trn(asset, positions, TrnType.COST_ADJUST, "0", "-1200"), positions, position)

        assertThat(position.moneyValues.values).allSatisfy {
            assertThat(it.costBasis).isEqualByComparingTo("0")
            assertThat(it.realisedGain).isEqualByComparingTo("200")
        }
    }

    @Test
    fun `cost adjust before the first purchase does not add to its cost`() {
        val asset = createAsset("TEST")
        val positions = Positions(createPortfolio())
        val position = positions.add(Position(asset, positions.portfolio))

        costAdjustBehaviour.accumulate(trn(asset, positions, TrnType.COST_ADJUST, "0", "800"), positions, position)
        buyBehaviour.accumulate(trn(asset, positions, TrnType.BUY, "10", "1000"), positions, position)

        assertThat(position.moneyValues.values).allSatisfy {
            assertThat(it.realisedGain).isEqualByComparingTo("-800")
            assertThat(it.costBasis).isEqualByComparingTo("1000")
        }
    }

    private fun trn(
        asset: Asset,
        positions: Positions,
        type: TrnType,
        quantity: String,
        amount: String
    ) = Trn(
        trnType = type,
        asset = asset,
        quantity = BigDecimal(quantity),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = positions.portfolio.currency,
        portfolio = positions.portfolio
    )

    @Test
    fun `cost adjust does not impact cash`() {
        assertThat(TrnType.isCashImpacted(TrnType.COST_ADJUST)).isFalse()
    }
}