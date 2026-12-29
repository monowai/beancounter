package com.beancounter.position.valuation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.irr.valued
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal

/**
 * A pension is known by the balances its owner states. When one changes and no money was recorded in between,
 * nobody said how much of the change was paid in or out: what it cost, and so its gain, is not known. Its
 * value is, so totals count the value and leave the pension out of the gain.
 */
class RestatedBalanceTest {
    private val portfolio = Portfolio("P", currency = USD, base = USD)
    private val pension =
        Asset(
            code = "PENSION",
            id = "PENSION",
            name = "Pension",
            market = Market("PRIVATE", currencyId = USD.code),
            category = AssetCategory.POLICY,
            assetCategory = AssetCategory(AssetCategory.POLICY, "Policy")
        )
    private val shares = Asset(code = "SHARES", id = "SHARES", name = "Shares", market = Market("US", USD.code))
    private val opened = VALUED_ON.minusYears(2)

    private fun trn(
        type: TrnType,
        amount: String,
        months: Long,
        asset: Asset = pension,
        units: String = amount
    ) = Trn(
        trnType = type,
        asset = asset,
        quantity = BigDecimal(units),
        tradeAmount = BigDecimal(amount),
        tradeDate = opened.plusMonths(months),
        tradeCurrency = USD,
        portfolio = portfolio
    )

    private fun stated(
        amount: String,
        months: Long
    ) = trn(TrnType.BALANCE, amount, months)

    private fun valuedWith(vararg trns: Trn): Positions =
        valued(
            portfolio,
            trns.toList(),
            mapOf(pension to "1", shares to "120").filterKeys { asset ->
                trns.any {
                    it.asset ==
                        asset
                }
            }
        )

    private val Positions.pension: MoneyValues
        get() = getOrThrow(this@RestatedBalanceTest.pension).getMoneyValues(Position.In.PORTFOLIO)
    private val Positions.total: Totals get() = totals.getValue(Position.In.PORTFOLIO)

    private fun assertGainUnknown(values: MoneyValues) =
        assertThat(
            with(values) {
                listOf(costValue, costBasis, averageCost, purchases, unrealisedGain, totalGain, roi, irr)
            }
        ).containsOnlyNulls()

    @ParameterizedTest
    @ValueSource(strings = ["200000", "60000"])
    fun `should not know the gain when another balance is stated with nothing recorded in between`(balance: String) {
        val values = valuedWith(stated("100000", 0), stated(balance, 6)).pension

        assertThat(values.marketValue).isEqualByComparingTo(balance)
        assertGainUnknown(values)
    }

    @Test
    fun `should count its value in the total, and name it as left out of the gain`() {
        val valued =
            valuedWith(trn(TrnType.BUY, "1000", 0, shares, "10"), stated("100000", 0), stated("200000", 6))

        val total = valued.total
        assertThat(total.marketValue).isEqualByComparingTo("201200")
        assertThat(total.purchases).isEqualByComparingTo("1000")
        assertThat(total.gain).isEqualByComparingTo("200")
        assertThat(total.irr)
            .isNotNull()
            .isEqualTo(valuedWith(trn(TrnType.BUY, "1000", 0, shares, "10")).total.irr)
        assertThat(total.leftOut)
            .containsExactly(LeftOut(pension.id, pension.code, pension.name, LeftOut.Reason.NO_COST))
        val byMarket =
            valued.groupReturns
                .getValue(GroupByPreference.MARKET_CURRENCY)
                .values
                .single()
        assertThat(byMarket[Position.In.PORTFOLIO]).isEqualTo(total.irr)
    }

    @Test
    fun `should not know the gain of a total with nothing else in it`() {
        val total = valuedWith(stated("100000", 0), stated("200000", 6)).total

        assertThat(total.marketValue).isEqualByComparingTo("200000")
        assertThat(listOf(total.purchases, total.gain, total.irr)).containsOnlyNulls()
    }

    @Test
    fun `should change nothing when the same balance is stated again`() {
        val values = valuedWith(stated("100000", 0), stated("100000", 6)).pension

        assertThat(values.costBasis).isEqualByComparingTo("100000")
        assertThat(values.purchases).isEqualByComparingTo("100000")
        assertThat(values.totalGain).isEqualByComparingTo("0")
    }

    @ParameterizedTest
    @ValueSource(strings = ["ADD", "BUY", "DEPOSIT"])
    fun `should take recorded contributions as the money moved, and the rest as gain`(type: TrnType) {
        val values = valuedWith(stated("100000", 0), trn(type, "20000", 3), stated("200000", 6)).pension

        assertThat(values.purchases).isEqualByComparingTo("120000")
        assertThat(values.costBasis).isEqualByComparingTo("120000")
        assertThat(values.totalGain).isEqualByComparingTo("80000")
        assertThat(values.irr).isPositive()
    }

    @ParameterizedTest
    @ValueSource(strings = ["REDUCE", "WITHDRAWAL"])
    fun `should take recorded withdrawals as the money moved, and the rest as gain`(type: TrnType) {
        val units = if (type == TrnType.WITHDRAWAL) "-20000" else "20000"
        val withdrawn = trn(type, "20000", 3, units = units)
        val values = valuedWith(stated("100000", 0), withdrawn, stated("110000", 6)).pension

        assertThat(values.costBasis).isEqualByComparingTo("80000")
        assertThat(values.totalGain).isEqualByComparingTo("30000")
    }

    @Test
    fun `should only take money recorded since the last balance`() {
        val valued =
            valuedWith(
                stated("100000", 0),
                trn(TrnType.ADD, "20000", 3),
                stated("200000", 6),
                stated("210000", 9)
            )

        assertGainUnknown(valued.pension)
    }

    @Test
    fun `should keep the gain unknown after later contributions, until it is fully closed`() {
        val unknown = arrayOf(stated("100000", 0), stated("200000", 3), trn(TrnType.ADD, "20000", 6))

        assertGainUnknown(valuedWith(*unknown).pension)
        assertGainUnknown(valuedWith(*unknown, stated("250000", 9)).pension)
        val again = valuedWith(*unknown, stated("0", 9), stated("50000", 12)).pension
        assertThat(again.costBasis).isEqualByComparingTo("50000")
        assertThat(again.unrealisedGain).isEqualByComparingTo("0")
        assertThat(again.totalGain).isNull()
    }

    @Test
    fun `should know the return of what was opened after an account of unknown cost was closed`() {
        val again = valuedWith(stated("1000", 0), stated("0", 3), stated("50000", 6)).pension

        assertThat(again.totalGain).isNull()
        assertThat(again.irr).isEqualByComparingTo("0")
        assertThat(again.lifetimeIrr).isNull()
    }

    @Test
    fun `should lose what is left of the cost when recorded withdrawals do not empty it`() {
        val withdrawn = trn(TrnType.WITHDRAWAL, "40000", 3, units = "-40000")
        val values = valuedWith(stated("100000", 0), withdrawn, stated("0", 6)).pension

        assertThat(values.costBasis).isEqualByComparingTo("0")
        assertThat(values.totalGain).isEqualByComparingTo("-60000")
    }

    @Test
    fun `should realise the gain when all of it is withdrawn`() {
        val all = trn(TrnType.WITHDRAWAL, "200000", 9, units = "-200000")
        val values =
            valuedWith(stated("100000", 0), trn(TrnType.DEPOSIT, "20000", 3), stated("200000", 6), all).pension

        assertThat(values.costBasis).isEqualByComparingTo("0")
        assertThat(values.totalGain).isEqualByComparingTo("80000")
    }

    @ParameterizedTest
    @ValueSource(strings = ["INCOME", "EXPENSE", "DEDUCTION"])
    fun `should not know the cost of a first balance that only income or costs came before`(type: TrnType) {
        val values = valuedWith(trn(type, "300", 0, units = "0"), stated("200000", 6)).pension

        assertThat(values.marketValue).isEqualByComparingTo("200000")
        assertGainUnknown(values)
    }

    @Test
    fun `should not take income for a contribution`() {
        val income = trn(TrnType.INCOME, "300", 3, units = "0")

        assertGainUnknown(valuedWith(stated("100000", 0), income, stated("200000", 6)).pension)
    }

    @Test
    fun `should know the cost of a first balance after income that was reversed`() {
        val income = trn(TrnType.INCOME, "300", 0, units = "0")
        val values = valuedWith(income, trn(TrnType.INCOME, "-300", 0, units = "0"), stated("200000", 6)).pension

        assertThat(values.costBasis).isEqualByComparingTo("200000")
    }

    @Test
    fun `should keep the gain when what was paid in has been withdrawn`() {
        val all = arrayOf(stated("100000", 0), trn(TrnType.ADD, "20000", 3), stated("200000", 6))
        val values = valuedWith(*all, trn(TrnType.WITHDRAWAL, "120000", 9, units = "-120000")).pension

        assertThat(values.marketValue).isEqualByComparingTo("80000")
        assertThat(values.totalGain).isEqualByComparingTo("80000")
    }

    @Test
    fun `should change nothing by an entry that is ignored`() {
        val valued = valuedWith(stated("100000", 0), trn(TrnType.IGNORE, "500", 3))

        assertThat(valued.pension).usingRecursiveComparison().isEqualTo(valuedWith(stated("100000", 0)).pension)
    }

    @Test
    fun `should take its share of the cost out with a withdrawal`() {
        val all = arrayOf(stated("100000", 0), trn(TrnType.DEPOSIT, "20000", 3), stated("200000", 6))
        val values = valuedWith(*all, trn(TrnType.WITHDRAWAL, "50000", 9, units = "-50000")).pension

        assertThat(values.purchases).isEqualByComparingTo("120000")
        assertThat(values.sales).isEqualByComparingTo("50000")
        assertThat(values.costBasis).isEqualByComparingTo("90000")
        assertThat(values.realisedGain).isEqualByComparingTo("20000")
        assertThat(values.totalGain).isEqualByComparingTo("80000")
    }

    @Test
    fun `should owe what more is taken from a loan`() {
        val values =
            valuedWith(stated("-1000", 0), trn(TrnType.WITHDRAWAL, "500", 3, units = "-500")).pension

        assertThat(values.marketValue).isEqualByComparingTo("-1500")
        assertThat(values.costBasis).isEqualByComparingTo("-1500")
        assertThat(values.sales).isEqualByComparingTo("500")
        assertThat(values.totalGain).isEqualByComparingTo("0")
    }

    @Test
    fun `should open a loan as an account above zero is, with the balance as what was paid in`() {
        val values = valuedWith(stated("-200000", 0)).pension

        assertThat(values.purchases).isEqualByComparingTo("-200000")
        assertThat(values.sales).isEqualByComparingTo("0")
        assertThat(values.costBasis).isEqualByComparingTo("-200000")
        assertThat(values.totalGain).isEqualByComparingTo("0")
    }

    @Test
    fun `should correct a balance by a later one of the same day`() {
        val corrected = valuedWith(stated("1000", 0), stated("1500", 0)).pension

        assertThat(corrected.costBasis).isEqualByComparingTo("1500")
        assertThat(corrected).usingRecursiveComparison().isEqualTo(valuedWith(stated("1500", 0)).pension)
    }

    @Test
    fun `should count a loan against the rest`() {
        val valued = valuedWith(trn(TrnType.BUY, "1000", 0, shares, "10"), stated("-200", 0))

        assertThat(valued.total.marketValue).isEqualByComparingTo("1000")
        assertThat(valued.pension.marketValue).isEqualByComparingTo("-200")
        assertThat(valued.pension.weight).isEqualByComparingTo("-0.2")
        assertThat(valued.getOrThrow(shares).getMoneyValues(Position.In.PORTFOLIO).weight).isEqualByComparingTo("1.2")
        assertThat(valued.total.leftOut).isEmpty()
    }

    @ParameterizedTest
    @CsvSource(
        "ADD, 120000.01",
        "ADD, 125000",
        "BUY, 119999.99",
        "BUY, 125000",
        "DEPOSIT, 120000.01",
        "DEPOSIT, 125000"
    )
    fun `should not know the change of a day a balance was stated on, with money recorded that day too`(
        type: TrnType,
        balance: String
    ) {
        val today = { type: TrnType, amount: String -> trn(type, amount, 0).copy(tradeDate = VALUED_ON) }
        val valued = valuedWith(stated("100000", 0), today(type, "20000"), today(TrnType.BALANCE, balance))

        assertThat(valued.pension.gainOnDay).isNull()
        assertThat(valued.total.leftOut.map { it.reason }).containsExactly(LeftOut.Reason.NO_COST)
    }

    @ParameterizedTest
    @CsvSource("ADD, 0", "BUY, 0", "BUY, 5000")
    fun `should know the change of a day whose balance confirms what the entries come to`(
        type: TrnType,
        gained: BigDecimal
    ) {
        val paid = BigDecimal("20000") - gained
        val today = trn(type, "$paid", 0, units = "20000").copy(tradeDate = VALUED_ON)
        val confirmed = trn(TrnType.BALANCE, "120000", 0).copy(tradeDate = VALUED_ON)
        val valued = valuedWith(stated("100000", 0), today, confirmed)

        assertThat(valued.isPensionRestated()).isFalse()
        assertThat(valued.pension.gainOnDay).isEqualByComparingTo(gained)
        assertThat(valued.total.leftOut).isEmpty()
    }

    @Test
    fun `should take the units of a balance whose amount was not stated`() {
        val values = valuedWith(trn(TrnType.BALANCE, "0", 0, units = "100000")).pension

        assertThat(values.marketValue).isEqualByComparingTo("100000")
        assertThat(values.costBasis).isEqualByComparingTo("100000")
    }

    @Test
    fun `should leave units moved in without an amount out of the gain only`() {
        val bought = trn(TrnType.BUY, "1000", 0, shares, "10")
        val valued = valuedWith(bought, trn(TrnType.ADD, "0", 1, pension, "500"))

        assertThat(valued.total.marketValue).isEqualByComparingTo("1700")
        assertThat(valued.total.gain).isEqualByComparingTo("200")
        assertThat(valued.total.leftOut.map { it.code to it.reason })
            .containsExactly("PENSION" to LeftOut.Reason.NO_COST)
    }

    @Test
    fun `should leave a balance restated on the day out of that day's change, and count the others`() {
        val today = trn(TrnType.BALANCE, "200000", 0).copy(tradeDate = VALUED_ON)
        val boughtToday = trn(TrnType.BUY, "1000", 0, shares, "10").copy(tradeDate = VALUED_ON)
        val valued = valuedWith(stated("100000", 0), boughtToday, today)

        assertThat(valued.pension.gainOnDay).isNull()
        assertThat(valued.total.gainOnDay).isEqualByComparingTo("200")
        assertThat(valued.total.leftOut.map { it.reason }).containsExactly(LeftOut.Reason.NO_COST)
        assertThat(valuedWith(stated("100000", 0), stated("200000", 6)).pension.gainOnDay)
            .isEqualByComparingTo("0")
    }

    @Test
    fun `should count the change of what was sold out today beside a balance restated on the day`() {
        val today = trn(TrnType.BALANCE, "200000", 0).copy(tradeDate = VALUED_ON)
        val bought = trn(TrnType.BUY, "1000", 0, shares, "10").copy(tradeDate = VALUED_ON)
        val sold = bought.copy(trnType = TrnType.SELL, tradeAmount = BigDecimal("1050"))

        val total = valuedWith(stated("100000", 0), bought, sold, today).total
        assertThat(total.gainOnDay).isEqualByComparingTo("50")
        assertThat(total.gainOnDayValue).isEqualByComparingTo("0")
        val without = valuedWith(stated("100000", 0), today).total
        assertThat(listOf(without.gainOnDay, without.gainOnDayValue)).containsOnlyNulls()
    }

    @Test
    fun `should not know the day's change of a balance stated that day, whatever was recorded before`() {
        val paidIn = trn(TrnType.ADD, "20000", 3)
        val today = trn(TrnType.BALANCE, "125000", 0).copy(tradeDate = VALUED_ON)
        val boughtToday = trn(TrnType.BUY, "1000", 0, shares, "10").copy(tradeDate = VALUED_ON)

        val valued = valuedWith(stated("100000", 0), paidIn, boughtToday, today)

        assertThat(valued.pension.gainOnDay).isNull()
        assertThat(valued.pension.totalGain).isEqualByComparingTo("5000")
        assertThat(valued.total.gainOnDay).isEqualByComparingTo("200")
        assertThat(valued.total.leftOut.map { it.code }).containsExactly("PENSION")
    }

    @Test
    fun `should measure what is bought or sold today of a private asset from or to the money it moved`() {
        val today = { type: TrnType, paid: String, units: String ->
            trn(type, paid, 0, units = units).copy(tradeDate = VALUED_ON)
        }

        assertThat(valuedWith(today(TrnType.BUY, "98000", "100000")).pension.gainOnDay)
            .isEqualByComparingTo("2000")
        assertThat(valuedWith(stated("100000", 0), today(TrnType.SELL, "30500", "30000")).pension.gainOnDay)
            .isEqualByComparingTo("500")
    }

    @Test
    fun `should know the change of what was bought and sold today without a price`() {
        val today = { type: TrnType, paid: String ->
            trn(type, paid, 0, shares, "10").copy(tradeDate = VALUED_ON)
        }
        val before = trn(TrnType.BUY, "1000", 0, shares, "10")
        val change = { trns: List<Trn> ->
            valued(portfolio, trns, emptyMap()).getOrThrow(shares).getMoneyValues(Position.In.BASE).gainOnDay
        }

        assertThat(change(listOf(today(TrnType.BUY, "1000"), today(TrnType.SELL, "1040")))).isEqualByComparingTo("40")
        assertThat(change(listOf(before, today(TrnType.SELL, "1040")))).isNull()
        assertThat(change(listOf(before, trn(TrnType.SELL, "1040", 3, shares, "10")))).isEqualByComparingTo("0")
    }

    @Test
    fun `should measure the day's change against what it counts, without a balance stated that day`() {
        val today = trn(TrnType.BALANCE, "125000", 0).copy(tradeDate = VALUED_ON)
        val boughtToday = trn(TrnType.BUY, "1000", 0, shares, "10").copy(tradeDate = VALUED_ON)

        val total = valuedWith(stated("100000", 0), boughtToday, today).total

        assertThat(total.marketValue).isEqualByComparingTo("126200")
        assertThat(total.gainOnDayValue).isEqualByComparingTo("1200")
        assertThat(total.getGainOnDayPercent()).isEqualByComparingTo("20")
        assertThat(valuedWith(stated("100000", 0), today).total.gainOnDayValue).isNull()
    }

    @Test
    fun `should say which balance was stated again on the day`() {
        val opened = stated("100000", 0)
        val today = { amount: String -> trn(TrnType.BALANCE, amount, 0).copy(tradeDate = VALUED_ON) }

        assertThat(valuedWith(opened, today("125000")).isPensionRestated()).isTrue()
        assertThat(valuedWith(opened, trn(TrnType.ADD, "20000", 3), today("125000")).isPensionRestated()).isTrue()
        assertThat(valuedWith(opened, today("100000")).isPensionRestated()).isFalse()
        assertThat(valuedWith(today("100000")).isPensionRestated()).isFalse()
        assertThat(valuedWith(opened, stated("125000", 3)).isPensionRestated()).isFalse()
    }

    /** As the response says it. */
    private fun Positions.isPensionRestated(): Boolean =
        BcJson.objectMapper
            .readTree(
                BcJson.objectMapper.writeValueAsString(getOrThrow(this@RestatedBalanceTest.pension))
            )["restatedOnDay"]
            .asBoolean()
}