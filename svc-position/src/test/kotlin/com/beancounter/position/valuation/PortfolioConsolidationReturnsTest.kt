package com.beancounter.position.valuation

import com.beancounter.client.FxService
import com.beancounter.client.services.StaticService
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.Crossing
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CostAdjustBehaviour
import com.beancounter.position.accumulation.DividendBehaviour
import com.beancounter.position.accumulation.ExpenseBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.TradeDayRates
import com.beancounter.position.accumulation.TrnBehaviourFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Summed portfolios report cost and cash flows in the reporting currency, at the rate of each trade's
 * day, and their cash flows from the day the holding they have together opened.
 */
class PortfolioConsolidationReturnsTest {
    private val gbp = Currency("GBP")
    private val bought = LocalDate.of(2024, 1, 2)
    private val asset = Asset("US-1", id = "US-1", market = Market("US", currencyId = "USD"))

    // USD 1,000 bought when it cost SGD 1,400 and, in the owner's base, NZD 1,500.
    private val source = Portfolio("P", currency = SGD, base = NZD)
    private val buy =
        Trn(
            trnType = TrnType.BUY,
            asset = asset,
            quantity = BigDecimal.TEN,
            tradeDate = bought,
            tradeAmount = BigDecimal("1000"),
            tradePortfolioRate = BigDecimal("1.40"),
            tradeBaseRate = BigDecimal("1.50"),
            portfolio = source
        )
    private val expense =
        buy.copy(trnType = TrnType.EXPENSE, tradeDate = bought.plusDays(1), tradeAmount = BigDecimal("20"))

    /** USD 1 buys GBP 0.80 on the day of the purchase and 0.75 the day after; no later day has a rate. */
    private val rates = mapOf(bought to "0.80", expense.tradeDate to "0.75")
    private val fxService =
        mock<FxService> {
            on { getRates(any(), any()) } doReturn FxResponse(FxPairResults())
            on { getBulkRates(any(), any()) } doReturn
                BulkFxResponse(
                    rates.entries.associate { (date, rate) ->
                        "$date" to
                            FxPairResults(
                                mapOf(
                                    IsoCurrencyPair("USD", "GBP") to FxRate(USD, gbp, BigDecimal(rate), date),
                                    IsoCurrencyPair("USD", "NZD") to FxRate(USD, NZD, BigDecimal("1.82"), date)
                                )
                            )
                    }
                )
        }
    private val accumulator =
        Accumulator(
            TrnBehaviourFactory(
                listOf(
                    BuyBehaviour(),
                    SellBehaviour(),
                    ExpenseBehaviour(),
                    DividendBehaviour(),
                    CostAdjustBehaviour()
                )
            )
        )

    private fun consolidated(
        target: Currency,
        vararg perPortfolio: List<Trn> = arrayOf(listOf(buy, expense))
    ): Position {
        val consolidation =
            PortfolioConsolidation(mock<StaticService> { on { getCurrency(target.code) } doReturn target })
        val context =
            consolidation.context(
                AggregateValuationRequest(listOf(source), value = false, targetCurrencyCode = target.code)
            )
        return together(context, *perPortfolio)
    }

    private fun together(
        context: Portfolio,
        vararg perPortfolio: List<Trn>
    ): Position {
        val tradeDayRates = TradeDayRates(fxService, mock { on { bearerToken } doReturn "token" })
        val accumulated =
            perPortfolio.map { trns ->
                val positions = Positions(context)
                tradeDayRates.restate(trns, context).forEach { accumulator.accumulate(it, positions) }
                source to positions
            }
        return PortfolioConsolidation(mock()).consolidate(context, accumulated).getOrThrow(asset)
    }

    private fun Position.portfolioView() =
        getMoneyValues(Position.In.PORTFOLIO).costBasis to cashFlowsIn(Position.In.PORTFOLIO).cashFlows.first()

    @Test
    fun `should report in the base currency at the rate of the trade's day`() {
        val (cost, flow) = consolidated(NZD).portfolioView()

        assertThat(cost).isEqualByComparingTo("1500")
        assertThat(flow).isEqualTo(CashFlow(-1500.0, bought))
    }

    @Test
    fun `should report in the trade currency as traded`() {
        val (cost, flow) = consolidated(USD).portfolioView()

        assertThat(cost).isEqualByComparingTo("1000")
        assertThat(flow).isEqualTo(CashFlow(-1000.0, bought))
    }

    @Test
    fun `should report in another currency at the market's rate of the trade's day`() {
        val holding = consolidated(gbp)
        val (cost, flow) = holding.portfolioView()

        assertThat(cost).isEqualByComparingTo("800")
        assertThat(flow).isEqualTo(CashFlow(-800.0, bought))
        assertThat(holding.getMoneyValues(Position.In.PORTFOLIO).expenses).isEqualByComparingTo("15")
        assertThat(holding.getMoneyValues(Position.In.TRADE).costBasis).isEqualByComparingTo("1000")
        assertThat(holding.getMoneyValues(Position.In.BASE).costBasis).isEqualByComparingTo("1500")
    }

    @Test
    fun `should not know the cost in a currency that has no rate for the trade's day`() {
        val holding = consolidated(gbp, listOf(buy.copy(tradeDate = bought.plusYears(1))))

        assertThat(holding.getMoneyValues(Position.In.PORTFOLIO).costBasis).isNull()
        assertThat(holding.cashFlowsIn(Position.In.PORTFOLIO).isKnown).isFalse()
        assertThat(holding.getMoneyValues(Position.In.TRADE).costBasis).isEqualByComparingTo("1000")
    }

    @Test
    fun `should add up what holding it cost at the rate of the day it was paid`() {
        assertThat(consolidated(NZD).getMoneyValues(Position.In.PORTFOLIO).expenses).isEqualByComparingTo("30")
    }

    @Test
    fun `should keep what one portfolio sold out of while another held on`() {
        val soldAndRebought =
            listOf(
                buy,
                sell(bought.plusDays(5)),
                buy.copy(tradeDate = bought.plusDays(9))
            )

        val flows = consolidated(USD, soldAndRebought, listOf(buy)).cashFlowsIn(Position.In.TRADE)

        assertThat(flows.cashFlows).hasSize(4)
        assertThat(flows.closedCycles).isEmpty()
    }

    @Test
    fun `should leave out what every portfolio had sold before it was bought again`() {
        val soldOut = listOf(buy, sell(bought.plusDays(5)))
        val boughtLater = listOf(buy.copy(tradeDate = bought.plusDays(9)))

        val holding = consolidated(USD, soldOut, boughtLater)

        assertThat(holding.dateValues.opened).isEqualTo(bought.plusDays(9))
        assertThat(holding.cashFlowsIn(Position.In.TRADE).cashFlows).containsExactly(
            CashFlow(-1000.0, bought.plusDays(9))
        )
        assertThat(holding.cashFlowsIn(Position.In.TRADE).closedCycles).hasSize(2)
    }

    @Test
    fun `should not carry on what was sold with units that came later, however long ago they were paid for`() {
        val paidFor = bought.minusDays(30)
        val cameLater =
            buy.copy(trnType = TrnType.ADD, tradeDate = bought.plusDays(9), costDate = paidFor)
        val paid = CashFlow(-1000.0, paidFor)

        val holding = consolidated(USD, listOf(buy, sell(bought.plusDays(5))), listOf(cameLater))
        assertThat(holding.dateValues.opened).isEqualTo(paidFor)
        assertThat(holding.cashFlowsIn(Position.In.TRADE).cashFlows).containsExactly(paid)
        assertThat(holding.cashFlowsIn(Position.In.TRADE).closedCycles).hasSize(2)

        // Those of a portfolio that kept them while another sold out are of one holding with it.
        val kept = consolidated(USD, listOf(buy, sell(bought.plusDays(15))), listOf(cameLater))
        assertThat(kept.dateValues.opened).isEqualTo(bought)
        assertThat(kept.cashFlowsIn(Position.In.TRADE).cashFlows).hasSize(3)
    }

    @Test
    fun `should keep what was sold on the day another portfolio held or bought it`() {
        val handedOver = bought.plusDays(5)
        val buyOn = { date: LocalDate -> listOf(buy.copy(tradeDate = date)) }

        val flows = consolidated(USD, listOf(buy, sell(handedOver)), buyOn(handedOver)).cashFlowsIn(Position.In.TRADE)
        val sameDay = consolidated(USD, listOf(buy, sell(bought)), buyOn(bought)).cashFlowsIn(Position.In.TRADE)

        assertThat(listOf(flows, sameDay).map { it.cashFlows.size }).containsOnly(3)
        assertThat(flows.closedCycles + sameDay.closedCycles).isEmpty()
    }

    @Test
    fun `should count a cost set after its portfolio sold out with the holding another has by then`() {
        val soldOut = listOf(buy, sell(bought.plusDays(5)))
        val reopened = bought.plusDays(9)
        val adjusted = { date: LocalDate, amount: String ->
            buy.copy(
                trnType = TrnType.COST_ADJUST,
                tradeDate = date,
                quantity = BigDecimal.ZERO,
                tradeAmount = BigDecimal(amount)
            )
        }
        val flowsWith = { adjustment: Trn ->
            consolidated(USD, soldOut + adjustment, listOf(buy.copy(tradeDate = reopened)))
                .cashFlowsIn(Position.In.TRADE)
                .cashFlows
        }

        // A cost is adjusted after the purchases of its day, whichever way it goes.
        listOf(reopened to "40", reopened to "-40", reopened.plusDays(1) to "40").forEach { (date, amount) ->
            assertThat(flowsWith(adjusted(date, amount)))
                .containsExactlyInAnyOrder(CashFlow(-1000.0, reopened), CashFlow(-amount.toDouble(), date))
        }
        assertThat(flowsWith(adjusted(reopened.minusDays(1), "40"))).containsExactly(CashFlow(-1000.0, reopened))
    }

    @Test
    fun `should not take a dividend of a portfolio that never held it for a holding`() {
        val dividend = buy.copy(trnType = TrnType.DIVI, tradeDate = bought.plusDays(9), quantity = BigDecimal.ZERO)

        val holding = consolidated(USD, listOf(buy, sell(bought.plusDays(5))), listOf(dividend))

        assertThat(holding.dateValues.opened).isEqualTo(bought)
        assertThat(holding.cashFlowsIn(Position.In.TRADE).cashFlows).hasSize(3)
    }

    @Test
    fun `should not need the cost of what a portfolio sold out of before another bought`() {
        val givenAway = buy.copy(trnType = TrnType.ADD, tradeAmount = BigDecimal.ZERO)
        val boughtLater = listOf(buy.copy(tradeDate = bought.plusDays(9)))

        val flows =
            consolidated(USD, listOf(givenAway, sell(bought.plusDays(5))), boughtLater).cashFlowsIn(Position.In.TRADE)

        assertThat(flows.isKnown).isTrue()
        assertThat(flows.lifetime().isKnown).isFalse()
    }

    @Test
    fun `should not count cash one portfolio moved to settle a trade of another as money in or out`() {
        val paid = moved("-900", "trade-1")
        val received = moved("900", "trade-1")
        val alone = moved("-50", "trade-2")
        val deposit = moved("900")

        val together = consolidatedCrossings(listOf(paid, alone, moved("-900")), listOf(received, deposit))

        assertThat(together.flowsOnDay.inflow).isEqualByComparingTo("900")
        assertThat(together.flowsOnDay.outflow).isEqualByComparingTo("-950")
    }

    /** Settles the trade [funds] names, when it names one. */
    private fun moved(
        amount: String,
        funds: String? = null
    ) = Crossing(asset, bought, BigDecimal(amount), isIn = !amount.startsWith("-"), funds = funds)

    private fun consolidatedCrossings(vararg perPortfolio: List<Crossing>): Positions {
        val each = perPortfolio.map { moved -> source to Positions(source).apply { crossings = moved } }
        return PortfolioConsolidation(mock()).consolidate(source, each)
    }

    @Test
    fun `should start again with what is bought on the day everything was sold`() {
        val sold = bought.plusDays(5)

        val flows =
            consolidated(USD, listOf(buy, sell(sold), buy.copy(tradeDate = sold))).cashFlowsIn(Position.In.TRADE)

        assertThat(flows.cashFlows).containsExactly(CashFlow(-1000.0, sold))
        assertThat(flows.closedCycles).containsExactly(CashFlow(-1000.0, bought), CashFlow(1200.0, sold))
    }

    private fun sell(date: LocalDate) =
        buy.copy(trnType = TrnType.SELL, tradeDate = date, tradeAmount = BigDecimal("1200"))

    private fun trade(
        type: TrnType,
        date: LocalDate,
        amount: String,
        portfolio: Portfolio
    ) = Trn(
        trnType = type,
        asset = asset,
        quantity = BigDecimal.TEN,
        tradeDate = date,
        tradeAmount = BigDecimal(amount),
        tradePortfolioRate = BigDecimal("1.40"),
        tradeBaseRate = BigDecimal("1.70"),
        portfolio = portfolio
    )

    @Test
    fun `should not take a purchase for an opening balance when another portfolio sold the same day`() {
        val seller = Portfolio("SELLER", currency = USD, base = USD)
        val buyer = Portfolio("BUYER", currency = USD, base = USD)
        val swapped = bought.plusYears(1)

        val position =
            together(
                seller,
                listOf(
                    trade(TrnType.BUY, bought, "1000", seller),
                    trade(TrnType.SELL, swapped, "1500", seller)
                ),
                listOf(trade(TrnType.BUY, swapped, "1500", buyer))
            )
        assertThat(
            position.periodicCashFlows
                .netByDay()
                .values
                .sumOf { it }
        ).isEqualByComparingTo("-1000")
    }

    @Test
    fun `should give views in one currency the same cost as their shared cash flows`() {
        val context = Portfolio("CONTEXT", currency = NZD, base = NZD)
        val other = Portfolio("OTHER", currency = SGD, base = Currency("GBP"))

        val position = together(context, emptyList(), listOf(trade(TrnType.BUY, bought, "1000", other)))

        // SGD 1,400 at 1.30, or USD 1,000 at 1.82. The GBP view, converted at its own rate, would come to another cost.
        listOf(Position.In.PORTFOLIO, Position.In.BASE).forEach { view ->
            assertThat(position.getMoneyValues(view).costBasis).describedAs("$view").isEqualByComparingTo("1820")
            assertThat(position.cashFlowsIn(view).cashFlows).containsExactly(CashFlow(-1820.0, bought))
        }
    }
}