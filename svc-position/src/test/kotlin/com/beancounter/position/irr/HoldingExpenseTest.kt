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
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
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
    private fun valued(vararg costs: Trn): Positions = valued(listOf(trn(TrnType.BUY, "500000", bought)) + costs)

    private fun valued(trns: List<Trn>): Positions =
        valued(
            portfolio,
            trns,
            mapOf(flat to "510000", usdCashBalance to "1"),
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

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["EXPENSE", "DEDUCTION"])
    fun `should give a returned cost back to the gain`(type: TrnType) {
        val after =
            valued(
                trn(type, "2000", bought.plusYears(1)),
                trn(type, "-500", bought.plusYears(1).plusDays(10))
            )

        assertThat(after.flatIn(Position.In.TRADE).totalGain).isEqualByComparingTo("8500")
    }

    @ParameterizedTest
    @ValueSource(strings = ["2000", "-2000"])
    fun `should take a deduction off the gain whichever way its cash is signed`(cash: String) {
        val recorded = trn(TrnType.DEDUCTION, "2000", bought.plusYears(1))
        val withCash = recorded.copy(cashAmount = BigDecimal(cash), cashCurrency = USD)

        listOf(withCash, withCash.copy(tradeAmount = BigDecimal.ZERO)).forEach {
            assertThat(valued(it).flatIn(Position.In.TRADE).totalGain).isEqualByComparingTo("8000")
        }
    }

    /** 3,000 NZD is 2,000 USD on the day it was paid. */
    private fun inNzd(
        type: TrnType,
        holdingRate: String? = null
    ) = trn(type, "3000", bought.plusYears(1), "1").copy(
        tradeCurrency = NZD,
        tradeBaseRate = if (holdingRate == null) TWO_THIRDS else BigDecimal.ONE,
        tradeHoldingRate = holdingRate?.let { TWO_THIRDS }
    )

    @ParameterizedTest
    @CsvSource("EXPENSE, 8000", "DEDUCTION, 8000", "DIVI, 12000", "INCOME, 12000")
    fun `should count money in another currency at the rate of its day, the same in gain and returns`(
        type: TrnType,
        gain: BigDecimal
    ) {
        val inUsd = valued(trn(type, "2000", bought.plusYears(1)))

        val after = valued(inNzd(type))

        listOf(Position.In.TRADE, Position.In.BASE).forEach { view ->
            val flatIn = after.flatIn(view)
            assertThat(flatIn.totalGain).describedAs("$view").isCloseTo(gain, within(BigDecimal("0.01")))
            assertThat(flatIn.roi).describedAs("$view").isEqualByComparingTo(inUsd.flatIn(view).roi)
            assertThat(flatIn.irr).describedAs("$view").isCloseTo(inUsd.flatIn(view).irr, within(BigDecimal("0.00001")))
        }
    }

    @Test
    fun `should count a purchase in another currency at the rate of its day`() {
        val more = inNzd(TrnType.BUY)

        val flatIn = valued(more).flatIn(Position.In.TRADE)

        assertThat(flatIn.costBasis).isCloseTo(BigDecimal("502000"), within(BigDecimal("0.01")))
    }

    @Test
    fun `should keep a holding in its own currency when a cost in another came first`() {
        val before = inNzd(TrnType.EXPENSE).copy(tradeDate = bought.minusDays(5))

        val flatIn = valued(listOf(before, trn(TrnType.BUY, "500000", bought))).flatIn(Position.In.TRADE)

        assertThat(flatIn.currency).isEqualTo(USD)
        assertThat(flatIn.totalGain).isCloseTo(BigDecimal("8000"), within(BigDecimal("0.01")))
    }

    @Test
    fun `should use the rate read for a currency that neither the portfolio nor its base shares`() {
        val nzd = Portfolio("P", currency = NZD, base = NZD)
        val rates = mapOf((USD to NZD) to "1.60")
        val buy = trn(TrnType.BUY, "500000", bought).copy(portfolio = nzd, tradeBaseRate = BigDecimal("1.5"))

        fun flat(cost: Trn) = valued(nzd, listOf(buy, cost.copy(portfolio = nzd)), mapOf(flat to "510000"), rates)

        val known = flat(inNzd(TrnType.EXPENSE, "read"))
        assertThat(known.flatIn(Position.In.TRADE).totalGain)
            .isCloseTo(BigDecimal("8000"), within(BigDecimal("0.01")))

        val unknown = flat(inNzd(TrnType.EXPENSE).copy(tradeBaseRate = BigDecimal.ONE))
        assertThat(unknown.flatIn(Position.In.TRADE).totalGain).isNull()
        assertThat(unknown.flatIn(Position.In.TRADE).roi).isNull()
        assertThat(unknown.flatIn(Position.In.TRADE).irr).isNull()
        assertThat(unknown.totals.getValue(Position.In.TRADE).gain).isNull()
        assertThat(unknown.totals.getValue(Position.In.TRADE).irr).isNull()
        // 816,000 less 750,000 less the 3,000, which is in NZD already.
        assertThat(unknown.flatIn(Position.In.BASE).totalGain).isEqualByComparingTo("63000")
        assertThat(unknown.flatIn(Position.In.BASE).irr).isNotNull()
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

    private companion object {
        val TWO_THIRDS = BigDecimal("0.66666667")
    }
}