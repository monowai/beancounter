package com.beancounter.position.marketvalue

import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.ReduceBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.SplitBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** A share that closed at 100 the day before and at 110 today. */
class GainOnDayTest {
    private val today = LocalDate.of(2024, 5, 15)
    private val yesterday = today.minusDays(1)
    private val portfolio = Portfolio("P", currency = SGD, base = USD)
    private val asset = Asset("AAA", id = "AAA", market = Market("US", currencyId = "USD"))
    private val accumulator =
        Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour(), SellBehaviour(), ReduceBehaviour(), SplitBehaviour())))
    private val rates = mapOf(IsoCurrencyPair("USD", "SGD") to FxRate(USD, SGD, BigDecimal("1.5"), today))

    @Test
    fun `should measure what was held before from the previous close`() {
        assertThat(gain(deal("10", "900", yesterday))).isEqualByComparingTo("100")
    }

    @Test
    fun `should measure units bought today from the price paid`() {
        val held = deal("10", "900", yesterday)
        val bought = deal("4", "460", today)

        assertThat(gain(held, bought)).isEqualByComparingTo("80")
        assertThat(gain(held, bought, view = Position.In.PORTFOLIO)).isEqualByComparingTo("120")
    }

    @Test
    fun `should measure units sold today to the price they fetched`() {
        assertThat(gain(deal("10", "900", yesterday), deal("4", "420", today, TrnType.SELL)))
            .isEqualByComparingTo("80")
        assertThat(gain(deal("10", "900", yesterday), deal("10", "1050", today, TrnType.SELL)))
            .isEqualByComparingTo("50")
    }

    @Test
    fun `should take units moved in or out today at what they are worth, not at the cost carried over`() {
        val held = deal("10", "900", yesterday)

        assertThat(gain(deal("4", "20", today, TrnType.ADD))).isEqualByComparingTo("0")
        assertThat(gain(held, deal("4", "20", today, TrnType.ADD))).isEqualByComparingTo("100")
        assertThat(gain(held, deal("4", "20", today, TrnType.REDUCE))).isEqualByComparingTo("100")
        assertThat(gain(held, deal("10", "20", today, TrnType.REDUCE))).isEqualByComparingTo("100")
    }

    @Test
    fun `should know the gain of units bought today without a previous close`() {
        assertThat(gain(deal("4", "460", today), previousClose = "0")).isEqualByComparingTo("-20")
        assertThat(gain(deal("1", "90", yesterday), deal("4", "460", today), previousClose = "0")).isNull()
    }

    @Test
    fun `should measure units from the price paid while the price is of a day before they were bought`() {
        val friday = MarketData(asset, yesterday, close = BigDecimal("110"), previousClose = BigDecimal("100"))

        assertThat(gain(deal("4", "460", today), price = friday)).isEqualByComparingTo("-20")
    }

    @Test
    fun `should know what a sale today gained when the last close is from before today`() {
        val lastClose = MarketData(asset, yesterday, close = BigDecimal("110"), previousClose = BigDecimal("100"))
        val held = deal("10", "900", yesterday.minusDays(9))

        assertThat(gain(held, deal("10", "1130", today, TrnType.SELL), price = lastClose)).isEqualByComparingTo("30")
    }

    @Test
    fun `should count the change of what was sold out since the day of the last price as of what is still held`() {
        val friday = MarketData(asset, today.minusDays(3), close = BigDecimal("110"), previousClose = BigDecimal("100"))
        val held = deal("10", "900", friday.priceDate.minusDays(9))
        val sold = { daysAgo: Long -> deal("10", "1130", today.minusDays(daysAgo), TrnType.SELL) }

        assertThat(gain(held, sold(3), price = friday)).isEqualByComparingTo("130")
        assertThat(gain(held, sold(1), price = friday)).isEqualByComparingTo("130")
        assertThat(gain(held, sold(5), price = friday)).isEqualByComparingTo("0")
    }

    @Test
    fun `should measure the units of every deal since an older price from what each was paid`() {
        val friday = MarketData(asset, today.minusDays(3), close = BigDecimal("110"), previousClose = BigDecimal("100"))
        val held = deal("10", "900", friday.priceDate.minusDays(9))
        val onFriday = deal("4", "460", friday.priceDate)
        val since = deal("1", "105", friday.priceDate.plusDays(1))

        // 10 units from 100, 4 from 115 and 1 from 105, all to 110.
        assertThat(gain(held, onFriday, since, price = friday)).isEqualByComparingTo("85")
    }

    @Test
    fun `should measure every deal since an older price when all was sold and some bought again`() {
        val price = MarketData(asset, today.minusDays(2), close = BigDecimal("110"), previousClose = BigDecimal("100"))
        val held = deal("10", "900", today.minusDays(9))
        val sold = deal("10", "1130", yesterday, TrnType.SELL)
        val again = deal("5", "560", today)

        // 10 units from 100 to 113, and 5 from 112 to 110.
        assertThat(gain(held, sold, again, price = price)).isEqualByComparingTo("120")
    }

    @Test
    fun `should count units dealt in before a split in the units of after it`() {
        val split = deal("2", "0", today, TrnType.SPLIT)
        val bought = deal("4", "460", yesterday)
        val halved = MarketData(asset, today, close = BigDecimal("55"), previousClose = BigDecimal("50"))
        val old = MarketData(asset, yesterday, close = BigDecimal("55"), previousClose = BigDecimal("50"))

        assertThat(gain(bought, split, price = halved)).isEqualByComparingTo("40")
        assertThat(gain(deal("10", "900", yesterday.minusDays(9)), bought, split, price = old))
            .isEqualByComparingTo("80")
    }

    @Test
    fun `should not know the change of a price from more than ten days before`() {
        val held = deal("10", "900", today.minusDays(40))
        val price = { days: Long ->
            MarketData(asset, today.minusDays(days), close = BigDecimal("110"), previousClose = BigDecimal("100"))
        }

        assertThat(gain(held, price = price(10))).isEqualByComparingTo("100")
        assertThat(gain(held, price = price(11))).isNull()
        assertThat(gain(held, deal("10", "1130", today, TrnType.SELL), price = price(11))).isNull()
        assertThat(gain(held, deal("10", "1130", today.minusDays(11), TrnType.SELL), price = price(30)))
            .isEqualByComparingTo("0")
    }

    @Test
    fun `should know the change of a private asset whenever it was last valued`() {
        val home = Asset("HOME", id = "HOME", market = Market("PRIVATE", currencyId = "USD"))
        val valued = MarketData(home, today.minusDays(400), close = BigDecimal("110"))
        val bought = deal("10", "900", today.minusDays(500)).copy(asset = home)

        assertThat(gain(bought, price = valued)).isEqualByComparingTo("0")
    }

    private fun gain(
        vararg deals: Trn,
        view: Position.In = Position.In.TRADE,
        previousClose: String = "100",
        price: MarketData =
            MarketData(asset, today, close = BigDecimal("110"), previousClose = BigDecimal(previousClose))
    ): BigDecimal? {
        val positions = Positions(portfolio)
        deals.forEach { accumulator.accumulate(it, positions) }
        return MarketValue(Gains()).value(positions, price, rates, today).getMoneyValues(view).gainOnDay
    }

    private fun deal(
        units: String,
        amount: String,
        date: LocalDate,
        type: TrnType = TrnType.BUY
    ) = Trn(
        trnType = type,
        asset = asset,
        tradeDate = date,
        quantity = BigDecimal(units),
        tradeAmount = BigDecimal(amount),
        tradePortfolioRate = BigDecimal("1.5"),
        portfolio = portfolio
    )
}