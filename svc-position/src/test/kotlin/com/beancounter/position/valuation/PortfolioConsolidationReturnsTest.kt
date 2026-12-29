package com.beancounter.position.valuation

import com.beancounter.client.FxService
import com.beancounter.client.services.StaticService
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.ExpenseBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.irr.IrrCalculator
import com.beancounter.position.irr.PositionIrr
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Summed portfolios report cost and cash flows in the reporting currency, at the rate of each
 * trade's day wherever the source portfolio already holds them in it.
 */
class PortfolioConsolidationReturnsTest {
    private val bought = LocalDate.of(2024, 1, 2)
    private val asset = Asset("US-1", id = "US-1", market = Market("US", currencyId = "USD"))
    private val spot =
        mapOf(
            IsoCurrencyPair("SGD", "USD") to FxRate(SGD, USD, BigDecimal("0.80"), bought),
            IsoCurrencyPair("SGD", "NZD") to FxRate(SGD, NZD, BigDecimal("1.30"), bought),
            IsoCurrencyPair("GBP", "NZD") to FxRate(Currency("GBP"), NZD, BigDecimal("2.30"), bought),
            IsoCurrencyPair("SGD", "GBP") to FxRate(SGD, Currency("GBP"), BigDecimal("0.60"), bought)
        )

    // USD 1,000 bought when it cost SGD 1,400 and, in the owner's base, NZD 1,500.
    private val source = Portfolio("P", currency = SGD, base = NZD)

    private fun consolidated(target: Currency): Position {
        val trn =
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
        val expense =
            trn.copy(
                trnType = TrnType.EXPENSE,
                tradeDate = bought.plusDays(1),
                tradeAmount = BigDecimal("20")
            )
        val positions = Positions(source)
        val accumulator = Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour(), ExpenseBehaviour())))
        listOf(trn, expense).forEach { accumulator.accumulate(it, positions) }
        val consolidation =
            PortfolioConsolidation(
                mock<FxService> { on { getRates(any(), any()) } doReturn FxResponse(FxPairResults(spot)) },
                mock { on { bearerToken } doReturn "token" },
                mock<StaticService> { on { getCurrency(target.code) } doReturn target }
            )
        return consolidation
            .consolidate(
                AggregateValuationRequest(listOf(source), value = false, targetCurrencyCode = target.code),
                listOf(source to positions)
            ).getOrThrow(asset)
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
    fun `should convert cost and cash flow alike when no view is in the reporting currency`() {
        val (cost, flow) = consolidated(Currency("GBP")).portfolioView()

        assertThat(cost).isEqualByComparingTo("840")
        assertThat(flow).isEqualTo(CashFlow(-840.0, bought))
    }

    @Test
    fun `should add up what holding it cost at the rate of the day it was paid`() {
        assertThat(consolidated(NZD).getMoneyValues(Position.In.PORTFOLIO).expenses).isEqualByComparingTo("30")
        assertThat(
            consolidated(Currency("GBP")).getMoneyValues(Position.In.PORTFOLIO).expenses
        ).isEqualByComparingTo("16.8")
    }

    private fun accumulated(
        portfolio: Portfolio,
        vararg trns: Trn
    ): Pair<Portfolio, Positions> {
        val positions = Positions(portfolio)
        val accumulator = Accumulator(TrnBehaviourFactory(listOf(BuyBehaviour(), SellBehaviour())))
        trns.forEach { accumulator.accumulate(it, positions) }
        return portfolio to positions
    }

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

    private fun together(vararg parts: Pair<Portfolio, Positions>): Position =
        PortfolioConsolidation(
            mock<FxService> { on { getRates(any(), any()) } doReturn FxResponse(FxPairResults(spot)) },
            mock { on { bearerToken } doReturn "token" },
            mock<StaticService>()
        ).consolidate(AggregateValuationRequest(parts.map { it.first }, value = false), parts.toList())
            .getOrThrow(asset)

    @Test
    fun `should not take a purchase for an opening balance when another portfolio sold the same day`() {
        val seller = Portfolio("SELLER", currency = USD, base = USD)
        val buyer = Portfolio("BUYER", currency = USD, base = USD)
        val swapped = bought.plusYears(1)

        val position =
            together(
                accumulated(
                    seller,
                    trade(TrnType.BUY, bought, "1000", seller),
                    trade(TrnType.SELL, swapped, "1500", seller)
                ),
                accumulated(buyer, trade(TrnType.BUY, swapped, "1500", buyer))
            )
        PositionIrr(IrrCalculator(dateUtils = DateUtils()))
            .anchorOpeningCostBasis(position, position.getMoneyValues(Position.In.TRADE))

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

        val position = together(accumulated(context), accumulated(other, trade(TrnType.BUY, bought, "1000", other)))

        // SGD 1,400 at 1.30. The GBP view, converted at its own rate, would come to another cost.
        listOf(Position.In.PORTFOLIO, Position.In.BASE).forEach { view ->
            assertThat(position.getMoneyValues(view).costBasis).describedAs("$view").isEqualByComparingTo("1820")
            assertThat(position.cashFlowsIn(view).cashFlows).containsExactly(CashFlow(-1820.0, bought))
        }
    }
}