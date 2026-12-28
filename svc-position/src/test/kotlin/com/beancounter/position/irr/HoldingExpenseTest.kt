package com.beancounter.position.irr

import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.usdCashBalance
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.time.LocalDate

/**
 * An expense or deduction recorded on a holding is a cost of holding it: it lowers the holding's
 * gain and returns, once, in every currency at the rate of its own day.
 */
class HoldingExpenseTest {
    private val flat = Asset("FLAT", id = "FLAT", market = Market("PRIVATE", currencyId = "USD"), category = "RE")
    private val bought = VALUED_ON.minusYears(2)
    private val portfolio = Portfolio("P", currency = NZD, base = USD)

    private fun trn(
        type: TrnType,
        amount: String,
        date: LocalDate,
        rate: String = "1.50"
    ) = Trn(
        trnType = type,
        asset = flat,
        quantity = if (type == TrnType.EXPENSE) BigDecimal.ZERO else BigDecimal.ONE,
        tradeDate = date,
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        tradePortfolioRate = BigDecimal(rate),
        portfolio = portfolio
    )

    /** A flat bought for 500,000 USD and worth 510,000, with [costs] recorded on it or elsewhere. */
    private fun valued(vararg costs: Trn): Positions =
        valued(
            portfolio,
            listOf(trn(TrnType.BUY, "500000", bought)) + costs,
            mapOf(flat to "510000"),
            mapOf((USD to NZD) to "1.60")
        )

    private fun Positions.flatIn(view: Position.In): MoneyValues = getOrThrow(flat).getMoneyValues(view)

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["EXPENSE", "DEDUCTION"])
    fun `should lower gain and returns by a cost recorded on a holding`(type: TrnType) {
        val before = valued()
        val after = valued(trn(type, "2000", bought.plusYears(1), "1.70"))

        listOf(Position.In.TRADE, Position.In.BASE).forEach { view ->
            assertThat(after.flatIn(view).totalGain).describedAs("$view").isEqualByComparingTo("8000")
            assertThat(after.flatIn(view).roi).describedAs("$view").isEqualByComparingTo("0.016")
            assertThat(after.flatIn(view).irr).describedAs("$view").isLessThan(before.flatIn(view).irr)
        }
        // 816,000 less 750,000, and the 2,000 at the 1.70 of the day it was paid.
        assertThat(after.flatIn(Position.In.PORTFOLIO).totalGain).isEqualByComparingTo("62600")
        assertThat(after.flatIn(Position.In.TRADE).costValue).isEqualByComparingTo("500000")
        assertThat(after.totals.getValue(Position.In.BASE).gain).isEqualByComparingTo("8000")
        assertThat(after.totals.getValue(Position.In.BASE).irr).isEqualByComparingTo(after.flatIn(Position.In.BASE).irr)
        assertThat(after.totals.getValue(Position.In.PORTFOLIO).gain).isEqualByComparingTo("62600")
    }

    @Test
    fun `should count a cost paid from cash once in what is owned and once in the gain`() {
        val cost =
            trn(TrnType.EXPENSE, "2000", bought.plusYears(1)).copy(
                cashAsset = usdCashBalance,
                cashCurrency = USD,
                cashAmount = BigDecimal("-2000")
            )

        val after = valued(cost)

        assertThat(after.getOrThrow(usdCashBalance).quantityValues.getTotal()).isEqualByComparingTo("-2000")
        assertThat(after.flatIn(Position.In.BASE).marketValue).isEqualByComparingTo("510000")
        assertThat(after.totals.getValue(Position.In.BASE).gain).isEqualByComparingTo("8000")
    }

    @Test
    fun `should lower the gain of a holding sold before its last cost came in`() {
        val after =
            valued(
                trn(TrnType.SELL, "510000", bought.plusYears(1)),
                trn(TrnType.EXPENSE, "2000", bought.plusYears(1).plusDays(10))
            )

        assertThat(after.flatIn(Position.In.TRADE).marketValue).isEqualByComparingTo("0")
        assertThat(after.flatIn(Position.In.TRADE).totalGain).isEqualByComparingTo("8000")
        assertThat(after.totals.getValue(Position.In.BASE).gain).isEqualByComparingTo("8000")
    }

    @Test
    fun `should give a returned cost back to the gain`() {
        val after =
            valued(
                trn(TrnType.EXPENSE, "2000", bought.plusYears(1)),
                trn(TrnType.EXPENSE, "-500", bought.plusYears(1).plusDays(10))
            )

        assertThat(after.flatIn(Position.In.TRADE).totalGain).isEqualByComparingTo("8500")
    }

    @Test
    fun `should change no holding by a deduction on cash`() {
        val tax =
            trn(
                TrnType.DEDUCTION,
                "2000",
                bought.plusYears(1)
            ).copy(asset = usdCashBalance, quantity = BigDecimal("2000"))

        val after = valued(tax)

        assertThat(after.flatIn(Position.In.TRADE).totalGain).isEqualByComparingTo("10000")
        assertThat(after.totals.getValue(Position.In.BASE).gain).isEqualByComparingTo("10000")
        assertThat(after.totals.getValue(Position.In.BASE).irr)
            .isEqualByComparingTo(valued().totals.getValue(Position.In.BASE).irr)
    }
}