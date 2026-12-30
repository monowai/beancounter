package com.beancounter.position.performance

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.DayFlows
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.accumulation.AccumulationOrder
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DeductionBehaviour
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.DividendBehaviour
import com.beancounter.position.accumulation.ExpenseBehaviour
import com.beancounter.position.accumulation.IncomeBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import com.beancounter.position.irr.TwrCalculator
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.irr.calculateSeries
import com.beancounter.position.irr.valued
import com.beancounter.position.performance.cache.CachedSnapshot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.time.LocalDate

/**
 * An income, expense, deduction or dividend is taken back by recording it again with the opposite
 * sign. The two together leave every figure as it was, whatever they were recorded on.
 */
class ReversedEntryTest {
    private val opened = VALUED_ON.minusYears(2)
    private val day = opened.plusMonths(3)
    private val dates = listOf(opened, day, day.plusDays(1), VALUED_ON)
    private val portfolio = Portfolio(id = "rev-pf", code = "REV", currency = USD, base = USD, owner = owner)

    private val history =
        listOf(
            trn(TrnType.DEPOSIT, cash, "1000", opened),
            trn(TrnType.BUY, listed, "500", opened).copy(quantity = BigDecimal.TEN),
            trn(TrnType.BUY, house, "200", opened).copy(quantity = BigDecimal.ONE)
        )

    @ParameterizedTest
    @MethodSource("entries")
    fun `should leave positions and growth as if neither was recorded when both are on one day`(
        type: TrnType,
        asset: Asset,
        cashAsset: Asset?
    ) {
        val with = history + trn(type, asset, "100", day, cashAsset) + trn(type, asset, "-100", day, cashAsset)

        assertThat(figures(with)).isEqualTo(figures(history))
        assertThat(growth(with)).isEqualTo(growth(history))
    }

    @ParameterizedTest
    @MethodSource("entries")
    fun `should leave the closing figures as if neither was recorded when it is taken back a day later`(
        type: TrnType,
        asset: Asset,
        cashAsset: Asset?
    ) {
        val with =
            history + trn(type, asset, "100", day, cashAsset) + trn(type, asset, "-100", day.plusDays(1), cashAsset)

        assertThat(figures(with, returns = false)).isEqualTo(figures(history, returns = false))
        val last = snapshots(with).last()
        assertThat(last.marketValue).isEqualByComparingTo(snapshots(history).last().marketValue)
        assertThat(last.netContributions).isEqualByComparingTo(snapshots(history).last().netContributions)
        assertThat(last.cumulativeDividends).isEqualByComparingTo("0")
    }

    @ParameterizedTest
    @MethodSource("entries")
    fun `should show no flow on a day an entry is taken back`(
        type: TrnType,
        asset: Asset,
        cashAsset: Asset?
    ) {
        val pair = listOf(trn(type, asset, "100", day, cashAsset), trn(type, asset, "-100", day, cashAsset))

        val positions = Positions(portfolio)
        val edge = EdgeCrossings(accumulator())
        (history + pair).forEach { edge.record(AccumulationOrder.Step(it), positions) }

        val flows = DayFlows.of(positions.crossings.filter { it.date == day })

        assertThat(flows.inflow).isEqualByComparingTo("0")
        assertThat(flows.outflow).isEqualByComparingTo("0")
    }

    private fun figures(
        trns: List<Trn>,
        returns: Boolean = true
    ): Map<String, List<String>> =
        valued(portfolio, trns, mapOf(listed to "60", house to "250", cash to "1"))
            .positions.values
            .associate { it.asset.code to it.figures(returns) }

    private fun Position.figures(returns: Boolean): List<String> {
        val money = getMoneyValues(Position.In.PORTFOLIO)
        val amounts =
            with(money) {
                listOf(
                    marketValue,
                    costBasis,
                    costValue,
                    purchases,
                    sales,
                    dividends,
                    expenses,
                    realisedGain,
                    totalGain
                )
            } + quantityValues.getTotal() + quantityValues.purchased + quantityValues.sold
        return (amounts + if (returns) listOf(money.roi, money.irr) else emptyList()).map { "${it?.plain()}" }
    }

    private fun snapshots(trns: List<Trn>): List<CachedSnapshot> {
        val prices =
            dates.associate { date ->
                "$date" to listOf(MarketData(listed, date, close = BigDecimal(if (date == opened) 50 else 60)))
            }
        val boundary = TwrBoundary()
        return SnapshotReplayer(accumulator(), boundary)
            .replay(portfolio, trns, dates, HistoricalPrices(BulkPriceResponse(prices), emptyMap(), boundary))
    }

    private fun growth(trns: List<Trn>): List<String> {
        val snapshots = snapshots(trns)
        return TwrCalculator().calculateSeries(snapshots.map { it.toValuation() }).map { "${it?.plain()}" } +
            snapshots.map { "${it.marketValue!!.plain()} ${it.netContributions!!.plain()}" }
    }

    private fun accumulator(): Accumulator {
        val cashAccumulator = CashAccumulator(CurrencyResolver())
        return Accumulator(
            TrnBehaviourFactory(
                listOf(
                    BuyBehaviour(),
                    ExpenseBehaviour(),
                    DividendBehaviour(),
                    IncomeBehaviour(),
                    DeductionBehaviour(cashAccumulator),
                    DepositBehaviour(cashAccumulator),
                    WithdrawalBehaviour(cashAccumulator)
                )
            )
        )
    }

    private fun BigDecimal.plain(): String = stripTrailingZeros().toPlainString()

    /** As bc-data stores it: the cash amount signed by what it does to cash, a cash entry's quantity too. */
    private fun trn(
        type: TrnType,
        asset: Asset,
        amount: String,
        date: LocalDate,
        cashAsset: Asset? = cash
    ): Trn {
        val cashAmount = BigDecimal(amount).let { if (TrnType.isCashCredited(type)) it else it.negate() }
        return Trn(
            trnType = type,
            tradeDate = date,
            asset = asset,
            quantity = if (TrnType.isCash(type)) cashAmount else BigDecimal(amount),
            price = BigDecimal.ONE,
            tradeAmount = BigDecimal(amount),
            tradeCurrency = USD,
            cashAsset = cashAsset,
            cashCurrency = cashAsset?.let { USD },
            cashAmount = cashAmount,
            portfolio = portfolio
        )
    }

    companion object {
        private val cash = asset("USD", Market("CASH", USD.code), AssetCategory.CASH)
        private val listed = asset("LISTED", Market("US", USD.code), "EQUITY")
        private val house = asset("HOUSE", Market(AssetTraits.PRIVATE_MARKET, USD.code), "RE")

        private fun asset(
            code: String,
            market: Market,
            category: String
        ) = Asset(code = code, id = code, name = code, market = market, category = category)

        @JvmStatic
        fun entries(): List<Arguments> =
            listOf(TrnType.INCOME, TrnType.EXPENSE, TrnType.DEDUCTION).map { arguments(it, cash, cash) } +
                listOf(TrnType.INCOME, TrnType.EXPENSE, TrnType.DEDUCTION, TrnType.DIVI).flatMap { type ->
                    listOf(listed, house).flatMap { asset ->
                        listOf(cash, null).map { arguments(type, asset, it) }
                    }
                }
    }
}