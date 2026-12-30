package com.beancounter.position.accumulation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.position.Constants.Companion.CASH
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.nzdCashBalance
import com.beancounter.position.Constants.Companion.usdCashBalance
import com.beancounter.position.hasAmount
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.math.BigDecimal
import java.math.BigDecimal.ONE
import java.math.BigDecimal.ZERO

/**
 * Buy the trade asset, sell the cash asset.
 */
@SpringBootTest(classes = [Accumulator::class])
class FxBuyBehaviourTest {
    @Autowired
    private lateinit var accumulator: Accumulator

    @Test
    fun `should accumulate FX buy transaction correctly`() {
        val trn =
            Trn(
                trnType = TrnType.FX_BUY,
                asset = usdCashBalance,
                // Buy
                quantity = BigDecimal("2500.00"),
                cashAsset = nzdCashBalance,
                cashCurrency = NZD,
                // Sell
                tradeCashRate = BigDecimal("1.5"),
                cashAmount = BigDecimal("-5000.00")
            )
        val positions = Positions()
        val usdPosition =
            accumulator.accumulate(
                trn,
                positions
            )
        // Fx affects two positions
        assertThat(positions.positions).containsKeys(
            toKey(usdCashBalance),
            toKey(nzdCashBalance)
        )
        // Primary Position
        assertThat(usdPosition.asset).isEqualTo(usdCashBalance)
        assertThat(usdPosition.quantityValues)
            .hasFieldOrPropertyWithValue(
                "total",
                trn.tradeAmount
            )
        // Cost tracking disabled for cash
        assertThat(usdPosition.moneyValues[Position.In.TRADE])
            .hasAmount(
                "costBasis",
                ZERO // Cost tracking disabled for cash
            ).hasAmount(
                "marketValue",
                ZERO
            ) // Not yet valued

        // Cost tracking disabled for cash
        assertThat(usdPosition.moneyValues[Position.In.BASE])
            .hasAmount(
                "costBasis",
                ZERO // Cost tracking disabled for cash
            )

        val nzdPosition = positions.positions[toKey(nzdCashBalance)]
        assertThat(nzdPosition!!.quantityValues)
            .hasFieldOrPropertyWithValue(
                "total",
                trn.cashAmount
            )
        // Cost tracking disabled for cash
        assertThat(nzdPosition.moneyValues[Position.In.TRADE])
            .hasAmount(
                "costBasis",
                ZERO // Cost tracking disabled for cash
            ).hasAmount(
                "costValue",
                ZERO // Cost tracking disabled for cash
            ).hasAmount(
                "marketValue",
                ZERO
            ) // Not yet valued
    }

    @Test
    fun `should track cost basis for FX transactions`() {
        // Test FX: Buy USD 2500 with NZD 3750
        val trn =
            Trn(
                trnType = TrnType.FX_BUY,
                asset = usdCashBalance,
                quantity = BigDecimal("2500.00"),
                cashAsset = nzdCashBalance,
                cashCurrency = NZD,
                tradeCashRate = BigDecimal("1.5"), // 1.5 NZD per USD
                cashAmount = BigDecimal("-3750.00"), // 2500 * 1.5 = 3750 NZD cost
                tradeBaseRate = BigDecimal("1.2"), // USD to NZD base rate
                tradePortfolioRate = BigDecimal("0.8") // USD to portfolio rate
            )
        val positions = Positions()
        val usdPosition = accumulator.accumulate(trn, positions)

        // For FX transactions, we should track cost in base currency (NZD)
        val usdBaseMoneyValues = usdPosition.moneyValues[Position.In.BASE]!!
        assertThat(usdBaseMoneyValues)
            .hasAmount("purchases", BigDecimal("3000.00")) // 2500 * 1.2
            .hasAmount("costBasis", ZERO) // Cost tracking disabled for cash

        // NZD cash position should also track the cost (1:1 for cash currency)
        val nzdPosition = positions.positions[toKey(nzdCashBalance)]!!
        assertThat(nzdPosition.moneyValues[Position.In.TRADE])
            .hasAmount("costBasis", ZERO) // Cost tracking disabled for cash
            .hasAmount("sales", BigDecimal("-3750.00")) // Negative because it's money going out
    }

    @Test
    fun `should take cash paid in another currency than the trade's from its own currency`() {
        // 2,500 USD for 3,750 NZD, in a portfolio kept in NZD that reports in SGD.
        val trn =
            Trn(
                trnType = TrnType.FX_BUY,
                asset = usdCashBalance,
                quantity = BigDecimal("2500"),
                cashAsset = nzdCashBalance,
                cashCurrency = NZD,
                tradeCashRate = BigDecimal("1.5"),
                cashAmount = BigDecimal("-3750"),
                tradeBaseRate = BigDecimal("1.2"),
                tradePortfolioRate = BigDecimal("1.5"),
                portfolio = Portfolio(id = "nzd", currency = NZD, base = SGD)
            )
        val positions = Positions(trn.portfolio)

        accumulator.accumulate(trn, positions)

        val paid = positions.positions.getValue(toKey(nzdCashBalance)).moneyValues
        assertThat(paid[Position.In.TRADE]).hasAmount("sales", BigDecimal("-3750"))
        assertThat(paid[Position.In.PORTFOLIO]).hasAmount("sales", BigDecimal("-3750"))
        assertThat(paid[Position.In.BASE]).hasAmount("sales", BigDecimal("-3000"))
    }

    @Test
    fun `should not track cost basis for simple deposits`() {
        // Test simple deposit: no cost calculation needed
        val trn =
            Trn(
                trnType = TrnType.DEPOSIT,
                asset = usdCashBalance,
                quantity = BigDecimal("1000.00"),
                cashCurrency = USD
            )
        val positions = Positions()
        val position = accumulator.accumulate(trn, positions)

        // Simple cash deposits should not have cost tracking
        assertThat(position.moneyValues[Position.In.TRADE])
            .hasAmount("costBasis", ZERO)
            .hasAmount("costValue", ZERO)
            .hasAmount("purchases", BigDecimal("1000.00"))
    }

    private val sgdCashAsset =
        Asset(
            code = "${SGD.code} ${TrnType.BALANCE}",
            id = "${SGD.code} ${TrnType.BALANCE}",
            name = "${SGD.code} Balance",
            market = Market(CASH.code),
            priceSymbol = SGD.code,
            category = CASH.code
        )
    private val sgPortfolio = Portfolio(id = "blah", code = "sgdThing", base = NZD, currency = USD)

    @Test
    fun `sgd Cash Balance after USD FX Buy`() {
        assertThat(sgdCashAsset).isNotNull
        val sgdCash = BigDecimal("8756.00")
        val deposit =
            Trn(
                callerRef = CallerRef(),
                asset = sgdCashAsset,
                cashAsset = sgdCashAsset,
                portfolio = sgPortfolio,
                cashCurrency = SGD,
                tradeCurrency = SGD,
                tradeCashRate = BigDecimal("1.2677"),
                tradeBaseRate = BigDecimal("1.2677"),
                tradePortfolioRate = BigDecimal("0.7427"),
                quantity = sgdCash,
                cashAmount = sgdCash,
                price = ONE,
                trnType = TrnType.DEPOSIT
            )
        val fxBuy =
            Trn(
                callerRef = CallerRef(),
                asset = usdCashBalance,
                trnType = TrnType.FX_BUY,
                cashAsset = sgdCashAsset,
                portfolio = sgPortfolio,
                cashCurrency = sgdCashAsset.market.currency,
                tradeCurrency = usdCashBalance.market.currency,
                quantity = BigDecimal("5822.00"),
                cashAmount = BigDecimal("-8000.00")
            )
        val positions = Positions(sgPortfolio)
        val sgdDeposit =
            accumulator.accumulate(
                deposit,
                positions
            )
        accumulator.accumulate(
            fxBuy,
            positions
        )
        assertThat(sgdDeposit).isNotNull
        val moneyValues = sgdDeposit.moneyValues
        assertThat(moneyValues).hasSize(3)
        assertThat(moneyValues[Position.In.TRADE]?.currency).isEqualTo(SGD)
        assertThat(moneyValues[Position.In.PORTFOLIO]?.currency).isEqualTo(USD)
        assertThat(moneyValues[Position.In.BASE]?.currency).isEqualTo(NZD)
    }

    @ParameterizedTest
    @ValueSource(strings = ["-8000.00", "8000.00"])
    fun `FX buy should take what it paid out of the cash it settles from, however the amount is signed`(
        cashAmount: String
    ) {
        val positions = Positions(sgPortfolio)
        val sgdPosition =
            accumulator.accumulate(
                Trn(
                    asset = sgdCashAsset,
                    cashAsset = sgdCashAsset,
                    portfolio = sgPortfolio,
                    cashCurrency = SGD,
                    tradeCurrency = SGD,
                    quantity = BigDecimal("8756.00"),
                    cashAmount = BigDecimal("8756.00"),
                    trnType = TrnType.DEPOSIT
                ),
                positions
            )
        accumulator.accumulate(
            Trn(
                asset = usdCashBalance,
                trnType = TrnType.FX_BUY,
                cashAsset = sgdCashAsset,
                portfolio = sgPortfolio,
                cashCurrency = SGD,
                tradeCurrency = usdCashBalance.market.currency,
                quantity = BigDecimal("5822.00"),
                cashAmount = BigDecimal(cashAmount)
            ),
            positions
        )

        assertThat(sgdPosition.quantityValues.getTotal()).isEqualByComparingTo("756.00")
        assertThat(sgdPosition.getMoneyValues(Position.In.TRADE, SGD).sales).isEqualByComparingTo("-8000.00")
    }
}