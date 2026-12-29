package com.beancounter.position.irr

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.USD
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The yearly return is of the current holding: it starts anew once all of it was sold, and in a view of several
 * portfolios once none of them held any.
 */
class HoldingCycleReturnTest {
    private val portfolio = Portfolio("P", currency = USD, base = USD)
    private val share = Asset("AAA", id = "AAA", market = Market("US", currencyId = "USD"))
    private val account =
        Asset(
            "SAVINGS",
            id = "SAVINGS",
            market = Market("PRIVATE", currencyId = "USD"),
            category = AssetCategory.POLICY,
            assetCategory = AssetCategory(AssetCategory.POLICY, "Policy")
        )
    private val longAgo = VALUED_ON.minusDays(300)
    private val lately = VALUED_ON.minusDays(100)

    private fun trn(
        type: TrnType,
        amount: String,
        date: LocalDate,
        asset: Asset = share,
        units: String = amount
    ) = Trn(
        trnType = type,
        asset = asset,
        quantity = BigDecimal(units),
        tradeDate = date,
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        portfolio = portfolio
    )

    private fun together(
        vararg perPortfolio: List<Trn>,
        asset: Asset = share
    ): MoneyValues =
        valuedTogether(portfolio, perPortfolio.toList(), mapOf(asset to "1"))
            .getOrThrow(asset)
            .getMoneyValues(Position.In.TRADE)

    private fun alone(
        trns: List<Trn>,
        asset: Asset = account
    ): MoneyValues = valued(portfolio, trns, mapOf(asset to "1")).getOrThrow(asset).getMoneyValues(Position.In.TRADE)

    private val soldOut = listOf(trn(TrnType.BUY, "1000", longAgo), trn(TrnType.SELL, "1000", longAgo.plusDays(30)))

    @Test
    fun `should start a new holding when an emptied account is paid into again`() {
        val trns =
            listOf(
                trn(TrnType.BALANCE, "1000", longAgo, account),
                trn(TrnType.SELL, "1200", longAgo.plusDays(30), account, units = "1000"),
                trn(TrnType.DEPOSIT, "500", lately, account)
            )

        val after = alone(trns)

        assertThat(after.irr).isEqualByComparingTo("0")
        assertThat(after.lifetimeIrr).isPositive()
        assertThat(after.purchases).isEqualByComparingTo("1500")
    }

    @Test
    fun `should start a new holding when an account stated at nothing is paid into again`() {
        val trns =
            listOf(
                trn(TrnType.BUY, "1000", longAgo, account),
                trn(TrnType.BALANCE, "0", longAgo, account),
                trn(TrnType.DEPOSIT, "500", lately, account)
            )

        assertThat(alone(trns).irr).isEqualByComparingTo("0")
    }

    @Test
    fun `should leave what another portfolio earned or paid before the current holding to the one before`() {
        listOf(TrnType.DIVI, TrnType.DEDUCTION).forEach { type ->
            val between = listOf(trn(type, "80", lately.minusDays(10), units = "0"))
            val after = together(soldOut, between + trn(TrnType.BUY, "1000", lately))

            assertThat(after.irr).describedAs("$type").isEqualByComparingTo("0")
        }
    }

    @Test
    fun `should leave a dividend on the day it is bought again to the holding before`() {
        val dividend = trn(TrnType.DIVI, "80", lately, units = "0")
        val bought = trn(TrnType.BUY, "1000", lately)

        assertThat(together(soldOut + bought, listOf(dividend)).irr).isEqualByComparingTo("0")
        assertThat(together(soldOut, listOf(dividend, bought)).irr).isEqualByComparingTo("0")
    }

    @Test
    fun `should count a dividend one portfolio got after it sold out while another held on`() {
        val dividend = trn(TrnType.DIVI, "100", VALUED_ON, units = "0")

        val after = together(soldOut + dividend, listOf(trn(TrnType.BUY, "1000", lately)))

        assertThat(after.irr?.toDouble()).isCloseTo(0.1, within(0.000001))
    }

    @Test
    fun `should give the holding of one portfolio alone the return it has there`() {
        val sold = longAgo.plusDays(30)
        val trns =
            listOf(
                trn(TrnType.BALANCE, "1000", longAgo, account),
                trn(TrnType.SELL, "900", sold, account, units = "1000"),
                trn(TrnType.BALANCE, "10", sold.plusDays(1), account)
            )

        assertThat(together(trns, emptyList(), asset = account).irr).isEqualByComparingTo(alone(trns).irr)
    }

    @Test
    fun `should know the cost of an account when what it was charged on its first day is taken back`() {
        val charged = trn(TrnType.DEDUCTION, "50", longAgo, account)
        val trns =
            listOf(
                charged,
                trn(TrnType.BALANCE, "1000", longAgo, account),
                charged.copy(tradeDate = lately, tradeAmount = BigDecimal("-50"))
            )

        val after = alone(trns)

        assertThat(after.costBasis).isEqualByComparingTo("1000")
        assertThat(after.purchases).isEqualByComparingTo("1000")
        assertThat(after.totalGain).isEqualByComparingTo("0")
        assertThat(alone(trns.dropLast(1)).costBasis).isNull()
    }
}