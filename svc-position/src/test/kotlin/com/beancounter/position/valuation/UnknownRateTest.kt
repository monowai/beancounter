package com.beancounter.position.valuation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Currency
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.irr.valued
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * An exchange rate that is not known makes what needs it unknown, never one: the views the rate leads
 * to. A holding with no value for want of today's rate is left out of their totals. The view in the holding's own currency is answered as usual.
 *
 * SHARES are bought for 1,000 USD in an NZD portfolio, and are worth 1,200 USD.
 */
class UnknownRateTest {
    private val portfolio = Portfolio("P", currency = NZD, base = NZD)
    private val shares = Asset(code = "SHARES", id = "SHARES", name = "Shares", market = Market("US", USD.code))
    private val bought = VALUED_ON.minusYears(2)
    private val rateNow = mapOf((USD to NZD) to "1.60")

    private val eur = Currency("EUR")
    private val euros = cash("EUR")
    private val pounds = cash("GBP")

    private fun cash(currency: String) =
        Asset(
            code = currency,
            id = currency,
            name = currency,
            market = Market("CASH", currencyId = currency),
            category = "CASH",
            assetCategory = AssetCategory(AssetCategory.CASH, "Cash")
        )

    private fun euros(
        type: TrnType,
        amount: String
    ) = trn(type, amount, "1", units = amount).copy(asset = euros, tradeCurrency = eur)

    private fun trn(
        type: TrnType,
        amount: String,
        rate: String,
        date: LocalDate = bought,
        units: String = "10"
    ) = Trn(
        trnType = type,
        asset = shares,
        quantity = BigDecimal(units),
        tradeDate = date,
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        tradePortfolioRate = BigDecimal(rate),
        tradeBaseRate = BigDecimal(rate),
        portfolio = portfolio
    )

    private fun valuedWith(
        rates: Map<Pair<Currency, Currency>, String>,
        vararg trns: Trn
    ): Positions = valued(portfolio, trns.toList(), mapOf(shares to "120"), rates)

    private fun Positions.returnOfOnlyClass() =
        groupReturns
            .getValue(GroupByPreference.ASSET_CLASS)
            .values
            .single()[Position.In.PORTFOLIO]

    private fun Positions.sharesIn(view: Position.In): MoneyValues = getOrThrow(shares).getMoneyValues(view)

    @Test
    fun `should answer in the holding's own currency when today's rate is not known`() {
        val valued = valuedWith(emptyMap(), trn(TrnType.BUY, "1000", "1.50"))

        val own = valued.sharesIn(Position.In.TRADE)
        assertThat(own.marketValue).isEqualByComparingTo("1200")
        assertThat(own.totalGain).isEqualByComparingTo("200")
        val inNzd = valued.sharesIn(Position.In.PORTFOLIO)
        assertThat(listOf(inNzd.marketValue, inNzd.unrealisedGain, inNzd.totalGain, inNzd.irr, inNzd.roi))
            .containsOnlyNulls()
        with(inNzd.priceData) { assertThat(listOf(open, high, low, close, previousClose, change)).containsOnlyNulls() }
        assertThat(inNzd.costValue).isEqualByComparingTo("1500")
    }

    @Test
    fun `should total and have the return of the holdings that have a rate, in each view its own`() {
        val local = Asset(code = "LOCAL", id = "LOCAL", name = "Local", market = Market("NZX", currencyId = NZD.code))
        val foreign = trn(TrnType.BUY, "1000", "1.50")
        val bought = trn(TrnType.BUY, "800", "1").copy(asset = local, tradeCurrency = NZD)
        val prices = mapOf(shares to "120", local to "100")

        val valued = valued(portfolio, listOf(foreign, bought), prices, emptyMap())
        val alone = valued(portfolio, listOf(bought), prices, emptyMap())

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(total.marketValue).isEqualByComparingTo("1000")
        assertThat(total.purchases).isEqualByComparingTo("800")
        assertThat(total.gain).isEqualByComparingTo("200")
        assertThat(total.irr).isNotNull().isEqualTo(alone.totals.getValue(Position.In.PORTFOLIO).irr)
        assertThat(total.leftOut)
            .containsExactly(LeftOut(shares.id, shares.code, shares.name, LeftOut.Reason.NO_RATE))
        val byCurrency =
            valued.groupReturns
                .getValue(GroupByPreference.ASSET_CLASS)
                .values
                .single()
        assertThat(byCurrency[Position.In.PORTFOLIO]).isEqualTo(total.irr)
    }

    @Test
    fun `should weigh by its own total in a view that leaves out cash the base view counts`() {
        val inUsdBase = Portfolio("P", currency = NZD, base = USD)
        val paidIn = euros(TrnType.DEPOSIT, "500")
        val trns = listOf(trn(TrnType.BUY, "1000", "1.50"), paidIn).map { it.copy(portfolio = inUsdBase) }
        val rates = mapOf((USD to NZD) to "1.60", (eur to USD) to "0.6")

        val valued = valued(inUsdBase, trns, mapOf(shares to "120", euros to "1"), rates)

        assertThat(valued.sharesIn(Position.In.BASE).weight).isEqualByComparingTo("0.8")
        assertThat(valued.sharesIn(Position.In.TRADE).weight).isEqualByComparingTo("0.8")
        assertThat(valued.sharesIn(Position.In.PORTFOLIO).weight).isEqualByComparingTo("1")
        assertThat(valued.getOrThrow(euros).getMoneyValues(Position.In.PORTFOLIO).weight).isNull()
    }

    @Test
    fun `should not know the total that an overdrawn account without a rate is left out of, but know the gain`() {
        val overdrawn = euros(TrnType.WITHDRAWAL, "500")
        val inPounds =
            trn(TrnType.DEPOSIT, "100", "1", units = "100")
                .copy(asset = pounds, tradeCurrency = Currency("GBP"))
        val trns = listOf(trn(TrnType.BUY, "1000", "1.50"), overdrawn, inPounds)

        val valued =
            valued(portfolio, trns, mapOf(shares to "120", euros to "1", pounds to "1"), rateNow)

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(listOf(total.marketValue, total.cash, total.irr, total.gainOnDayValue)).containsOnlyNulls()
        assertThat(total.getGainOnDayPercent()).isNull()
        assertThat(valued.positions.values.map { it.getMoneyValues(Position.In.PORTFOLIO).weight }).containsOnlyNulls()
        assertThat(total.purchases).isEqualByComparingTo("1500")
        assertThat(total.gain).isEqualByComparingTo("420")
        assertThat(
            total.gainOnDay
        ).isEqualTo(valuedWith(rateNow, trns.first()).totals[Position.In.PORTFOLIO]?.gainOnDay)
        assertThat(total.leftOut.associate { it.code to it.debt }).isEqualTo(mapOf("EUR" to true, "GBP" to false))
        // The shares are a group without the debt.
        assertThat(valued.returnOfOnlyClass()).isNotNull()
    }

    @Test
    fun `should have no return of a group that a loan without a rate is left out of`() {
        val loan = Asset(code = "LOAN", id = "LOAN", name = "Loan", market = Market("PRIVATE", currencyId = "EUR"))
        val stated = trn(TrnType.BALANCE, "-500", "1.70", units = "-500").copy(asset = loan, tradeCurrency = eur)
        val trns = listOf(trn(TrnType.BUY, "1000", "1.50"), stated)

        val valued = valued(portfolio, trns, mapOf(shares to "120", loan to "1"), rateNow)

        assertThat(valued.totals.getValue(Position.In.PORTFOLIO).leftOut).singleElement().matches { it.debt }
        assertThat(valued.returnOfOnlyClass()).isNull()
    }

    @Test
    fun `should not know what is held when all there is is an overdrawn account without a rate`() {
        val total =
            valued(portfolio, listOf(euros(TrnType.WITHDRAWAL, "500")), mapOf(euros to "1"), emptyMap())
                .totals
                .getValue(Position.In.PORTFOLIO)

        assertThat(listOf(total.marketValue, total.cash)).containsOnlyNulls()
        assertThat(total.leftOut)
            .containsExactly(LeftOut("EUR", "EUR", "EUR", LeftOut.Reason.NO_RATE, debt = true))
    }

    @Test
    fun `should need no rate for what is worth nothing, nor for a cost, gain or flow of nothing`() {
        val worthless = trn(TrnType.BUY, "0", "0", date = VALUED_ON)
        val drawn = listOf(euros(TrnType.DEPOSIT, "500"), euros(TrnType.WITHDRAWAL, "500"))
        val local = Asset(code = "LOCAL", id = "LOCAL", name = "Local", market = Market("NZX", currencyId = NZD.code))
        val held = trn(TrnType.BUY, "800", "1").copy(asset = local, tradeCurrency = NZD)

        val prices = mapOf(shares to "0", local to "100", euros to "1")

        val valued = valued(portfolio, drawn + worthless + held, prices)

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(total.leftOut).isEmpty()
        assertThat(total.marketValue).isEqualByComparingTo("1000")
        assertThat(total.gain).isEqualByComparingTo("200")
        assertThat(valued.flowsOnDay.isZero()).isTrue()
        with(valued.sharesIn(Position.In.PORTFOLIO)) {
            assertThat(listOf(marketValue, costValue, unrealisedGain, totalGain, gainOnDay, weight))
                .allSatisfy { assertThat(it).isEqualByComparingTo("0") }
        }

        // What it cost is lost, at the rate of the day it was paid.
        val lost = valued(portfolio, listOf(trn(TrnType.BUY, "1000", "1.50"), held), prices)
        // A price of nothing says none of the day before, so how much of that was today is not known.
        assertThat(lost.totals.getValue(Position.In.PORTFOLIO).leftOut)
            .containsExactly(LeftOut.of(shares, LeftOut.Reason.NO_CHANGE))
        assertThat(lost.sharesIn(Position.In.PORTFOLIO).totalGain).isEqualByComparingTo("-1500")
    }

    @Test
    fun `should lose only the total of the view that can't convert an overdrawn account`() {
        val inUsdBase = Portfolio("P", currency = NZD, base = USD)
        val trns =
            listOf(trn(TrnType.BUY, "1000", "1.50"), euros(TrnType.WITHDRAWAL, "500"))
                .map { it.copy(portfolio = inUsdBase) }
        val rates = mapOf((USD to NZD) to "1.60", (eur to USD) to "0.6")

        val valued = valued(inUsdBase, trns, mapOf(shares to "120", euros to "1"), rates)

        assertThat(valued.totals.getValue(Position.In.BASE).marketValue).isEqualByComparingTo("900")
        assertThat(valued.sharesIn(Position.In.BASE).weight).isEqualByComparingTo("1.333333")
        assertThat(valued.sharesIn(Position.In.TRADE).weight).isEqualByComparingTo("1.333333")
        assertThat(valued.totals.getValue(Position.In.PORTFOLIO).marketValue).isNull()
        assertThat(valued.sharesIn(Position.In.PORTFOLIO).weight).isNull()
    }

    @Test
    fun `should have the return of a group in the currency of the holdings it counts`() {
        val local = Asset(code = "LOCAL", id = "LOCAL", name = "Local", market = Market("NZX", currencyId = NZD.code))
        val unpriced = trn(TrnType.BUY, "800", "1").copy(asset = local, tradeCurrency = NZD)

        val valued =
            valued(portfolio, listOf(trn(TrnType.BUY, "1000", "1.50"), unpriced), mapOf(shares to "120"), rateNow)

        val together =
            valued.groupReturns
                .getValue(GroupByPreference.ASSET_CLASS)
                .values
                .single()
        assertThat(together[Position.In.TRADE])
            .isNotNull()
            .isEqualTo(valued.sharesIn(Position.In.TRADE).irr)
    }

    @Test
    fun `should not know the cost, nor what is worked out from it, of a purchase with no rate`() {
        val valued =
            valuedWith(rateNow, trn(TrnType.BUY, "1000", "0"), trn(TrnType.DIVI, "50", "1.50", bought.plusYears(1)))

        val inNzd = valued.sharesIn(Position.In.PORTFOLIO)
        assertThat(listOf(inNzd.costBasis, inNzd.costValue, inNzd.averageCost, inNzd.purchases)).containsOnlyNulls()
        assertThat(listOf(inNzd.unrealisedGain, inNzd.totalGain, inNzd.roi, inNzd.irr)).containsOnlyNulls()
        assertThat(inNzd.marketValue).isEqualByComparingTo("1920")
        assertThat(inNzd.dividends).isEqualByComparingTo("75")
        assertThat(inNzd.sales).isEqualByComparingTo("0")
        assertThat(valued.sharesIn(Position.In.TRADE).totalGain).isEqualByComparingTo("250")
        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(listOf(total.purchases, total.gain, total.irr)).containsOnlyNulls()
        assertThat(total.income).isEqualByComparingTo("75")
    }

    @Test
    fun `should name no account for the rate a deposit did not have, as every figure is complete`() {
        val paidIn = euros(TrnType.DEPOSIT, "500").copy(tradePortfolioRate = BigDecimal.ZERO)
        val rates = rateNow + mapOf((eur to NZD) to "1.80")
        val valued =
            valued(
                portfolio,
                listOf(trn(TrnType.BUY, "1000", "1.50"), paidIn),
                mapOf(shares to "120", euros to "1"),
                rates
            )

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(total.marketValue).isEqualByComparingTo("2820")
        assertThat(total.gain).isEqualByComparingTo("420")
        assertThat(total.leftOut).isEmpty()

        val alone = valued(portfolio, listOf(paidIn), mapOf(euros to "1"), rates)
        val account = alone.totals.getValue(Position.In.PORTFOLIO)
        assertThat(account.marketValue).isEqualByComparingTo("900")
        assertThat(account.leftOut).isEmpty()
    }

    @Test
    fun `should not know the gain of a holding whose cost is in a third currency without a rate`() {
        // Worth 1,300 in its own currency; 500 of its cost was paid in pounds, on a day they had no rate.
        val local = trn(TrnType.BUY, "700", "1.50")
        val inPounds =
            trn(
                TrnType.BUY,
                "500",
                "0"
            ).copy(tradeCurrency = Currency("GBP"), tradeBaseRate = BigDecimal.ZERO)
        val valued = valued(portfolio, listOf(local, inPounds), mapOf(shares to "65"), rateNow)

        listOf(Position.In.TRADE, Position.In.PORTFOLIO).forEach { view ->
            val inView = valued.sharesIn(view)
            assertThat(inView.marketValue).describedAs("$view").isNotNull()
            assertThat(inView.unrealisedGain).describedAs("$view").isNull()
            assertThat(inView.totalGain).describedAs("$view").isNull()
        }
    }

    @Test
    fun `should make nothing of an income or a cost taken back the same day, whatever the rate`() {
        listOf(TrnType.DIVI, TrnType.INCOME, TrnType.EXPENSE, TrnType.DEDUCTION).forEach { type ->
            listOf("0" to "0", "0" to "1.40", "1.40" to "0").forEach { (rate, reversedAt) ->
                val day = bought.plusYears(1)
                val valued =
                    valuedWith(
                        rateNow,
                        trn(TrnType.BUY, "1000", "1.50"),
                        trn(type, "50", rate, day),
                        trn(type, "-50", reversedAt, day)
                    )

                val inNzd = valued.sharesIn(Position.In.PORTFOLIO)
                assertThat(inNzd.dividends).describedAs("$type").isEqualByComparingTo("0")
                assertThat(inNzd.expenses).describedAs("$type").isEqualByComparingTo("0")
                assertThat(inNzd.totalGain).describedAs("$type").isEqualByComparingTo("420")
                assertThat(inNzd.irr).isNotNull()
                assertThat(valued.totals.getValue(Position.In.PORTFOLIO).leftOut).isEmpty()
            }
        }
        val nextDay = trn(TrnType.DIVI, "-50", "0", bought.plusDays(2))
        val apart = valuedWith(rateNow, trn(TrnType.BUY, "1000", "1.50"), trn(TrnType.DIVI, "50", "0"), nextDay)
        assertThat(apart.sharesIn(Position.In.PORTFOLIO).dividends).isNull()
    }

    @Test
    fun `should leave a holding out of the figures a dividend with no rate is in, and of no other`() {
        val local = Asset(code = "LOCAL", id = "LOCAL", name = "Local", market = Market("NZX", currencyId = NZD.code))
        val bought = trn(TrnType.BUY, "800", "1").copy(asset = local, tradeCurrency = NZD)
        val paid = trn(TrnType.DIVI, "20", "1", this.bought.plusYears(1)).copy(asset = local, tradeCurrency = NZD)
        val unrated = trn(TrnType.DIVI, "50", "0", this.bought.plusYears(1))
        val trns = listOf(trn(TrnType.BUY, "1000", "1.50"), bought, unrated, paid)
        val valued = valued(portfolio, trns, mapOf(shares to "120", local to "100"), rateNow)

        val total = valued.totals.getValue(Position.In.PORTFOLIO)
        assertThat(total.marketValue).isEqualByComparingTo("2920")
        assertThat(total.purchases).isEqualByComparingTo("2300")
        assertThat(total.income).isEqualByComparingTo("20")
        assertThat(total.gain).isEqualByComparingTo("220")
        assertThat(total.leftOut.map { it.code to it.reason }).containsExactly("SHARES" to LeftOut.Reason.NO_COST)
        assertThat(total.leftOut.single().figures)
            .containsExactlyInAnyOrder(LeftOut.Figure.GAIN, LeftOut.Figure.INCOME)
    }

    @Test
    fun `should name the account whose interest has no rate beside one that earned none`() {
        val paidIn = trn(TrnType.DEPOSIT, "5", "2", units = "5").copy(asset = pounds, tradeCurrency = Currency("GBP"))
        val other = euros(TrnType.DEPOSIT, "100")
        val interest =
            trn(TrnType.INCOME, "5", "0", units = "0").copy(asset = pounds, tradeCurrency = Currency("GBP"))
        val rates = mapOf((eur to NZD) to "1.80", (Currency("GBP") to NZD) to "2.10")
        val total =
            valued(portfolio, listOf(other, paidIn, interest), mapOf(euros to "1", pounds to "1"), rates)
                .totals
                .getValue(Position.In.PORTFOLIO)

        assertThat(total.marketValue).isEqualByComparingTo("190.5")
        assertThat(total.leftOut.map { it.code to it.reason }).containsExactly("GBP" to LeftOut.Reason.NO_COST)
        assertThat(total.leftOut.single().figures).containsExactly(LeftOut.Figure.INCOME)
    }

    @Test
    fun `should not know the gain of a sale with no rate, but know nothing is held any more`() {
        val valued =
            valuedWith(rateNow, trn(TrnType.BUY, "1000", "1.50"), trn(TrnType.SELL, "1100", "0", bought.plusYears(1)))

        val inNzd = valued.sharesIn(Position.In.PORTFOLIO)
        assertThat(listOf(inNzd.sales, inNzd.realisedGain, inNzd.totalGain, inNzd.irr)).containsOnlyNulls()
        assertThat(inNzd.costBasis).isEqualByComparingTo("0")
        assertThat(inNzd.marketValue).isEqualByComparingTo("0")
    }

    @Test
    fun `should know the return of a holding bought again after one with no rate was sold`() {
        val again = bought.plusYears(1)
        val valued =
            valuedWith(
                rateNow,
                trn(TrnType.BUY, "1000", "0"),
                trn(TrnType.SELL, "1100", "1.50", bought.plusMonths(1)),
                trn(TrnType.BUY, "1000", "1.50", again)
            )

        val inNzd = valued.sharesIn(Position.In.PORTFOLIO)
        assertThat(inNzd.costBasis).isEqualByComparingTo("1500")
        assertThat(inNzd.unrealisedGain).isEqualByComparingTo("420")
        assertThat(listOf(inNzd.totalGain, inNzd.lifetimeIrr)).containsOnlyNulls()
    }
}