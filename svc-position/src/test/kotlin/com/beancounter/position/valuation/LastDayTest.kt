package com.beancounter.position.valuation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.DayFlows
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.irr.valued
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.LocalDate

/** What is known of a holding on the day it was sold out, or of one that could not be measured in part. In USD. */
class LastDayTest {
    private val portfolio = Portfolio("last-day", currency = USD, base = USD)
    private val share = Asset(code = "SHARE", id = "SHARE", name = "Share", market = Market("US"))
    private val abroad = Asset(code = "FAR", id = "FAR", name = "Far", market = Market("LON", currencyId = "GBP"))
    private val house = Asset(code = "HOUSE", id = "HOUSE", name = "House", market = Market("PRIVATE"))
    private val before = VALUED_ON.minusMonths(2)

    @Test
    fun `should measure what was sold out on a day without a price from the last close of at most ten days before`() {
        val trns =
            listOf(
                trn(TrnType.BUY, share, "100", "50000", before),
                trn(TrnType.SELL, share, "170", "68000"),
                trn(TrnType.BUY, share, "70", "30000")
            )
        val change = { days: Long ->
            valued(portfolio, trns, mapOf(share to "390"), pricedOn = VALUED_ON.minusDays(days)).of(share).gainOnDay
        }

        // 68,000 came in, 30,000 went out, and 100 at 390 were there.
        assertThat(change(1)).isEqualByComparingTo("-1000")
        assertThat(change(10)).isEqualByComparingTo("-1000")
        assertThat(change(11)).isNull()
        assertThat(valued(portfolio, trns, emptyMap()).of(share).gainOnDay).isNull()
    }

    @Test
    fun `should know the money of a day beside units of no known worth, and name them`() {
        val day =
            valued(
                portfolio,
                listOf(
                    trn(TrnType.BUY, share, "300", "30000", before),
                    trn(TrnType.BUY, share, "200", "40000"),
                    trn(TrnType.REDUCE, share, "500", "0")
                ),
                emptyMap()
            )

        assertThat(day.flowsOnDay).isEqualTo(DayFlows(BigDecimal("40000"), null))
        assertThat(day.getOrThrow(share).isChangeLeftOut).isTrue()
        assertThat(day.total.leftOut).containsExactly(LeftOut.of(share, LeftOut.Reason.NO_CHANGE))
    }

    @Test
    fun `should only know what units gained that left without a price when the entry states their value`() {
        val held = trn(TrnType.BUY, share, "200", "20000", before)
        val gone = { type: TrnType, amount: String ->
            valued(
                portfolio,
                listOf(held, trn(type, share, "200", amount)),
                mapOf(share to "103"),
                pricedOn = VALUED_ON.minusDays(1)
            )
        }

        val moved = gone(TrnType.REDUCE, "0")
        assertThat(moved.of(share).gainOnDay).isNull()
        assertThat(moved.total.leftOut).containsExactly(LeftOut.of(share, LeftOut.Reason.NO_CHANGE))
        listOf(TrnType.SELL, TrnType.REDUCE).forEach {
            val stated = gone(it, "20000")
            assertThat(stated.of(share).gainOnDay).isEqualByComparingTo("-600")
            assertThat(stated.total.leftOut).isEmpty()
        }
    }

    @Test
    fun `should know the change of what was sold that day, though it is nothing, beside one that is not known`() {
        val trns =
            listOf(
                trn(TrnType.BUY, house, "100", "90", before),
                trn(TrnType.SELL, house, "100", "100"),
                trn(TrnType.ADD, share, "10", "900", before)
            )

        val total =
            valued(
                portfolio,
                trns,
                mapOf(house to "1", share to "80"),
                pricedOn = VALUED_ON.minusDays(11)
            ).total
        assertThat(total.gainOnDay).isEqualByComparingTo("0")
        assertThat(total.leftOut).containsExactly(LeftOut.of(share, LeftOut.Reason.NO_CHANGE))
        val soldBefore = trns.map { if (it.trnType == TrnType.SELL) it.copy(tradeDate = before.plusDays(9)) else it }
        assertThat(
            valued(
                portfolio,
                soldBefore,
                mapOf(house to "1", share to "80"),
                pricedOn = VALUED_ON.minusDays(11)
            ).total.gainOnDay
        ).isNull()
    }

    @Test
    fun `should take nothing for known because an account beside it is stated at nothing`() {
        val moved = trn(TrnType.ADD, share, "10", "0", before)
        val nothing = trn(TrnType.BALANCE, house, "0", "0", before)

        val total = valued(portfolio, listOf(moved, nothing), mapOf(house to "1", share to "80")).total
        assertThat(total.marketValue).isEqualByComparingTo("800")
        assertThat(listOf(total.purchases, total.gain)).containsOnlyNulls()
    }

    @Test
    fun `should take units moved in at the rate the deal states when the day has none`() {
        val moved = trn(TrnType.ADD, abroad, "10", "95")

        assertThat(valued(portfolio, listOf(moved), mapOf(abroad to "8")).flowsOnDay)
            .isEqualTo(DayFlows(BigDecimal("100.00"), BigDecimal.ZERO))
        val unrated = moved.copy(tradePortfolioRate = BigDecimal.ZERO)
        assertThat(valued(portfolio, listOf(unrated), mapOf(abroad to "8")).flowsOnDay).isEqualTo(DayFlows(null, null))
    }

    @Test
    fun `should name what left on a day without a price, and nothing that left before`() {
        val held = trn(TrnType.BUY, share, "200", "20000", before)

        val left = valued(portfolio, listOf(held, trn(TrnType.REDUCE, share, "200", "20000")), emptyMap())
        assertThat(left.flowsOnDay).isEqualTo(DayFlows(null, null))
        assertThat(left.total.leftOut).containsExactly(LeftOut.of(share, LeftOut.Reason.NO_CHANGE))

        val gone = trn(TrnType.REDUCE, share, "200", "20000", before.plusDays(3))
        assertThat(valued(portfolio, listOf(held, gone), emptyMap()).total.leftOut).isEmpty()
    }

    @Test
    fun `should realise nothing by a cost that is added to one not known`() {
        val sold =
            listOf(
                trn(TrnType.BUY, share, "10", "1000", before),
                trn(TrnType.SELL, share, "10", "1200", before.plusDays(1))
            )
        val moved = trn(TrnType.ADD, share, "10", "0", before.plusDays(2))
        val adjusted = { amount: String -> trn(TrnType.COST_ADJUST, share, "0", amount, before.plusDays(3)) }
        val realised = { trns: List<Trn> -> valued(portfolio, trns, mapOf(share to "90")).of(share).realisedGain }

        assertThat(realised(listOf(moved, adjusted("200")))).isEqualByComparingTo("0")
        assertThat(realised(sold + moved + adjusted("200"))).isEqualByComparingTo("200")
        // What comes back can be more than it cost.
        assertThat(realised(listOf(moved, adjusted("-200")))).isNull()
    }

    @Test
    fun `should open an account anew with a balance stated on the day a sale emptied it`() {
        val first = trn(TrnType.BALANCE, house, "110000", "110000", before)
        val sold = trn(TrnType.SELL, house, "110000", "120000")
        val again = trn(TrnType.BALANCE, house, "1000", "1000")

        listOf(listOf(first, sold, again), listOf(first, again, sold)).forEach { trns ->
            val valued = valued(portfolio, trns, mapOf(house to "1"))

            val values = valued.of(house)
            assertThat(values.costBasis).isEqualByComparingTo("1000")
            assertThat(values.purchases).isEqualByComparingTo("111000")
            assertThat(values.totalGain).isEqualByComparingTo("10000")
            assertThat(values.lifetimeIrr).isNotNull()
            // What it gained on that day alone is still not known.
            assertThat(valued.getOrThrow(house).restatedOnDay).isTrue()
            assertThat(values.gainOnDay).isNull()
        }
    }

    @Test
    fun `should know the cost of a balance after one of nothing, whatever it was charged in between`() {
        val nothing = trn(TrnType.BALANCE, house, "0", "0", before)
        val fee = trn(TrnType.EXPENSE, house, "0", "50", before)
        val stated = trn(TrnType.BALANCE, house, "1000", "1000", before.plusDays(1))

        listOf(listOf(nothing, fee, stated), listOf(fee, nothing, stated)).forEach { trns ->
            val valued = valued(portfolio, trns, mapOf(house to "1"))

            assertThat(valued.of(house).costBasis).isEqualByComparingTo("1000")
            assertThat(valued.total.leftOut).isEmpty()
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [0, 1])
    fun `should pool a group in its currency beside a holding of another that only had an entry taken back`(
        days: Long
    ) {
        val held = trn(TrnType.BUY, share, "10", "1000", before)
        val fee = trn(TrnType.EXPENSE, abroad, "0", "50", before.plusDays(3))
        val back = fee.copy(tradeAmount = BigDecimal("-50"), tradeDate = fee.tradeDate.plusDays(days))
        val closes = mapOf(share to "110")
        val rates = mapOf((Currency("GBP") to USD) to "1.25")

        val alone = valued(portfolio, listOf(held), closes).tradeReturn
        val beside = valued(portfolio, listOf(held, fee, back), closes, rates).tradeReturn

        assertThat(alone).isNotNull()
        // Taken back another day it is money that was out in between, in its own currency.
        if (days == 0L) assertThat(beside).isEqualTo(alone) else assertThat(beside).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = ["1", "0", ""])
    fun `should name no holding in a total for being kept out of performance`(close: String) {
        val closes = if (close.isEmpty()) emptyMap() else mapOf(house to close)
        val stated = trn(TrnType.BALANCE, house, "110000", "110000", before)
        val restated = trn(TrnType.BALANCE, house, "120000", "120000")
        val broughtIn = trn(TrnType.ADD, house, "110000", "110000", before)

        listOf(listOf(stated), listOf(stated, restated), listOf(broughtIn)).forEach { trns ->
            assertThat(valued(portfolio, trns, closes).totals.values.flatMap { it.leftOut })
                .noneMatch { it.reason == LeftOut.Reason.NOT_MEASURED }
        }
    }

    /** Of all that has no sector, in the currency it trades in. */
    private val Positions.tradeReturn
        get() =
            groupReturns
                .getValue(GroupByPreference.SECTOR)
                .values
                .single()[Position.In.TRADE]

    private fun Positions.of(asset: Asset): MoneyValues = getOrThrow(asset).getMoneyValues(Position.In.PORTFOLIO)

    private val Positions.total get() = totals.getValue(Position.In.PORTFOLIO)

    private fun trn(
        type: TrnType,
        asset: Asset,
        units: String,
        amount: String,
        date: LocalDate = VALUED_ON
    ) = Trn(
        trnType = type,
        asset = asset,
        tradeDate = date,
        quantity = BigDecimal(units),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = asset.market.currency,
        tradePortfolioRate = if (asset == abroad) BigDecimal("1.25") else BigDecimal.ONE,
        tradeBaseRate = if (asset == abroad) BigDecimal("1.25") else BigDecimal.ONE,
        portfolio = portfolio
    )
}