package com.beancounter.position.performance

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BalanceBehaviour
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CostAdjustBehaviour
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DeductionBehaviour
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.DividendBehaviour
import com.beancounter.position.accumulation.ExpenseBehaviour
import com.beancounter.position.accumulation.FxBuyBehaviour
import com.beancounter.position.accumulation.IncomeBehaviour
import com.beancounter.position.accumulation.ReduceBehaviour
import com.beancounter.position.accumulation.SellBehaviour
import com.beancounter.position.accumulation.SplitBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import com.beancounter.position.performance.cache.CachedSnapshot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A flow on a day that is not valued would read as growth, so every trn that carries one must make
 * its day a valuation date.
 */
class SnapshotReplayerTest {
    private val opened = LocalDate.of(2026, 3, 2)
    private val day = LocalDate.of(2026, 3, 11)
    private val end = LocalDate.of(2026, 3, 20)
    private val portfolio = Portfolio(id = "sr-pf", code = "SR", currency = USD, base = USD, owner = owner)
    private val cash = asset("USD", Market("CASH", USD.code), AssetCategory.CASH)
    private val listed = asset("LISTED", Market("US", USD.code), "EQUITY")
    private val excluded = asset("HOUSE", Market(AssetTraits.PRIVATE_MARKET, USD.code), "EQUITY")
    private val boundary = TwrBoundary()
    private val replayer = SnapshotReplayer(accumulator(), boundary)

    /** Trns of [type] that production accepts: on cash, a listed asset and one growth leaves out, settled inside or outside. */
    private fun trnsOf(type: TrnType): List<Trn> {
        val assets =
            if (TrnType.isCash(type) ||
                type == TrnType.FX_BUY
            ) {
                listOf(cash)
            } else {
                listOf(cash, listed, excluded)
            }
        return assets.flatMap { asset -> listOf(cash, null).map { trn(type, asset, day, it) } }
    }

    private fun flowOn(trn: Trn): BigDecimal? = snapshots(trn).single { it.valuationDate == day }.externalCashFlow

    private fun snapshots(trn: Trn): List<CachedSnapshot> {
        val held =
            listOf(
                cash,
                listed,
                excluded
            ).map { trn(TrnType.ADD, it, opened, null).copy(quantity = BigDecimal(100)) }
        val prices =
            listOf(opened, day, end).associate {
                "$it" to
                    listOf(MarketData(listed, it, close = BigDecimal(12)))
            }
        return replayer.replay(
            portfolio,
            held + trn,
            listOf(opened, day, end),
            HistoricalPrices(BulkPriceResponse(prices), emptyMap(), boundary)
        )
    }

    // IGNORE has no behaviour: a trn of it is refused, so it never carries a flow.
    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["IGNORE"], mode = EnumSource.Mode.EXCLUDE)
    fun `should value every day that has a flow`(type: TrnType) {
        assertThat(trnsOf(type).filter { flowOn(it)?.signum() != 0 }).allSatisfy {
            assertThat(boundary.isFlowEvent(it)).isTrue()
            assertThat(replayer.valuationDates(listOf(it), opened, end)).contains(day)
        }
    }

    @Test
    fun `should count dividends of what growth measures, and with other income all it earned`() {
        fun earned(
            type: TrnType,
            asset: Asset
        ) = snapshots(trn(type, asset, day, cash)).last().let {
            it.cumulativeDividends?.toInt() to it.cumulativeIncome?.toInt()
        }

        assertThat(listOf(TrnType.DIVI, TrnType.INCOME).map { earned(it, listed) })
            .containsExactly(20 to 20, 0 to 20)
        assertThat(listOf(TrnType.DIVI, TrnType.INCOME).map { earned(it, excluded) })
            .containsExactly(0 to 0, 0 to 0)
    }

    @Test
    fun `should find a flow in every kind of trn that can carry one`() {
        val withFlow =
            TrnType.entries.filter {
                it != TrnType.IGNORE &&
                    trnsOf(it).any { trn -> flowOn(trn)?.signum() != 0 }
            }

        assertThat(withFlow).containsExactlyInAnyOrder(
            *TrnType.entries
                .minus(setOf(TrnType.SPLIT, TrnType.COST_ADJUST, TrnType.IGNORE))
                .toTypedArray()
        )
    }

    private fun trn(
        type: TrnType,
        asset: Asset,
        date: LocalDate,
        cashAsset: Asset?
    ) = Trn(
        trnType = type,
        tradeDate = date,
        asset = asset,
        quantity = BigDecimal(2),
        price = BigDecimal.TEN,
        tradeAmount = BigDecimal(20),
        tradeCurrency = USD,
        cashAsset = cashAsset,
        cashCurrency = cashAsset?.let { USD },
        cashAmount = if (TrnType.isCashCredited(type)) BigDecimal(20) else BigDecimal(-20),
        portfolio = portfolio
    )

    private fun asset(
        code: String,
        market: Market,
        category: String
    ) = Asset(code = code, id = "$code-id", name = code, market = market, category = category)

    private fun accumulator(): Accumulator {
        val currencies = CurrencyResolver()
        val cashAccumulator = CashAccumulator(currencies)
        return Accumulator(
            TrnBehaviourFactory(
                listOf(
                    BuyBehaviour(),
                    SellBehaviour(currencies),
                    ReduceBehaviour(currencies),
                    DividendBehaviour(),
                    SplitBehaviour(),
                    CostAdjustBehaviour(),
                    BalanceBehaviour(currencies),
                    DepositBehaviour(cashAccumulator),
                    WithdrawalBehaviour(cashAccumulator),
                    DeductionBehaviour(cashAccumulator),
                    IncomeBehaviour(),
                    ExpenseBehaviour(),
                    FxBuyBehaviour(currencies)
                )
            )
        )
    }
}