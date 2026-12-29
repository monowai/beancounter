package com.beancounter.position.accumulation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.QuantityValues
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.PROP_COST_BASIS
import com.beancounter.position.Constants.Companion.PROP_COST_VALUE
import com.beancounter.position.Constants.Companion.PROP_CURRENCY
import com.beancounter.position.Constants.Companion.PROP_SALES
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.IrrCalculator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Verify behaviour around balance behaviour assumptions.
 */
@SpringBootTest(classes = [Accumulator::class])
class BalanceBehaviourTest {
    @Autowired
    private lateinit var accumulator: Accumulator

    companion object {
        private const val RUBY_CPF = "RUBY-CPF"
    }

    @Test
    fun `cash Balance with no FX`() {
        val portfolio =
            Portfolio(
                Constants.TEST,
                currency = USD,
                base = NZD
            )
        val trn =
            Trn(
                trnType = TrnType.BALANCE,
                asset = Constants.nzdCashBalance,
                quantity = BigDecimal("10000.00"),
                cashCurrency = NZD,
                tradeCashRate = BigDecimal.ONE,
                tradeBaseRate = BigDecimal.ONE,
                tradePortfolioRate = BigDecimal.ONE,
                portfolio = portfolio
            )
        val positions = Positions(portfolio)
        val position =
            accumulator.accumulate(
                trn,
                positions
            )

        assertThat(
            position.getMoneyValues(Position.In.PORTFOLIO)
        ).hasFieldOrPropertyWithValue(
            PROP_CURRENCY,
            USD
        ).hasFieldOrPropertyWithValue(
            PROP_COST_VALUE,
            BigDecimal.ZERO
        ).hasFieldOrPropertyWithValue(
            PROP_SALES,
            BigDecimal.ZERO
        )

        assertThat(
            position.getMoneyValues(Position.In.BASE)
        ).hasFieldOrPropertyWithValue(
            PROP_CURRENCY,
            NZD
        ).hasFieldOrPropertyWithValue(
            PROP_COST_VALUE,
            BigDecimal.ZERO
        ).hasFieldOrPropertyWithValue(
            PROP_COST_BASIS,
            BigDecimal.ZERO
        ).hasFieldOrPropertyWithValue(
            PROP_SALES,
            BigDecimal.ZERO
        )
    }

    @Test
    fun `policy Balance tracks cost equal to tradeAmount so gain is zero`() {
        // Regression: pension/CPF positions loaded via a single BALANCE
        // transaction reported a 100% gain because CashCost reset cost
        // to zero. For non-cash assets, a BALANCE snapshot is both the
        // contribution-to-date and the current value, so cost must equal
        // tradeAmount (gain = MV - cost = 0).
        val portfolio =
            Portfolio(
                Constants.TEST,
                currency = SGD,
                base = SGD
            )
        val cpfAsset =
            Asset(
                code = RUBY_CPF,
                id = RUBY_CPF,
                name = "Ruby CPF",
                market = Market("PRIVATE"),
                priceSymbol = RUBY_CPF,
                category = AssetCategory.POLICY
            )
        val balance = BigDecimal("250000.00")
        val trn =
            Trn(
                trnType = TrnType.BALANCE,
                asset = cpfAsset,
                quantity = balance,
                tradeAmount = balance,
                cashCurrency = SGD,
                tradeCurrency = SGD,
                tradeCashRate = BigDecimal.ONE,
                tradeBaseRate = BigDecimal.ONE,
                tradePortfolioRate = BigDecimal.ONE,
                portfolio = portfolio
            )
        val positions = Positions(portfolio)
        val position =
            accumulator.accumulate(
                trn,
                positions
            )

        assertThat(
            position.getMoneyValues(Position.In.PORTFOLIO)
        ).hasFieldOrPropertyWithValue(
            PROP_COST_BASIS,
            balance
        ).hasFieldOrPropertyWithValue(
            PROP_COST_VALUE,
            balance
        )
        assertThat(
            position.getMoneyValues(Position.In.BASE)
        ).hasFieldOrPropertyWithValue(
            PROP_COST_BASIS,
            balance
        ).hasFieldOrPropertyWithValue(
            PROP_COST_VALUE,
            balance
        )
    }

    private fun cpfPolicyAsset() =
        Asset(
            code = RUBY_CPF,
            id = RUBY_CPF,
            name = "Ruby CPF",
            market = Market("PRIVATE", currencyId = SGD.code),
            priceSymbol = RUBY_CPF,
            category = AssetCategory.POLICY
        )

    private fun balanceTrn(
        portfolio: Portfolio,
        asset: Asset,
        qty: BigDecimal,
        contribution: BigDecimal? = null
    ) = Trn(
        trnType = TrnType.BALANCE,
        asset = asset,
        quantity = qty,
        tradeAmount = qty,
        contribution = contribution,
        cashCurrency = SGD,
        tradeCurrency = SGD,
        tradeCashRate = BigDecimal.ONE,
        tradeBaseRate = BigDecimal.ONE,
        tradePortfolioRate = BigDecimal.ONE,
        portfolio = portfolio
    )

    @Test
    fun `second BALANCE without a contribution leaves the cost unknown`() {
        // The increase could be all contribution or all interest, and nothing recorded says which. Cost
        // that tracked the balance claimed it was all paid in.
        val portfolio = Portfolio(Constants.TEST, currency = SGD, base = SGD)
        val cpfAsset = cpfPolicyAsset()
        val secondBalance = BigDecimal("260000.00")
        val positions = Positions(portfolio)

        accumulator.accumulate(balanceTrn(portfolio, cpfAsset, BigDecimal("250000.00")), positions)
        val position = accumulator.accumulate(balanceTrn(portfolio, cpfAsset, secondBalance), positions)

        assertThat(position.quantityValues.purchased).isEqualByComparingTo(secondBalance)
        assertThat(position.moneyValues.values).allSatisfy {
            assertThat(listOf(it.costBasis, it.costValue, it.averageCost, it.purchases)).containsOnlyNulls()
        }
    }

    @Test
    fun `second BALANCE grows cost by the contribution so only interest is gain`() {
        // First snapshot pins the starting principal (250,000). The second
        // snapshot is 260,000 with a recognised contribution of 8,000, so
        // cost = 250,000 + 8,000 = 258,000 and unrealised gain = 260,000 -
        // 258,000 = 2,000 (the interest), NOT the full 10,000 delta.
        val portfolio = Portfolio(Constants.TEST, currency = SGD, base = SGD)
        val cpfAsset = cpfPolicyAsset()
        val positions = Positions(portfolio)
        val expectedCost = BigDecimal("258000.00")

        accumulator.accumulate(balanceTrn(portfolio, cpfAsset, BigDecimal("250000.00")), positions)
        val position =
            accumulator.accumulate(
                balanceTrn(portfolio, cpfAsset, BigDecimal("260000.00"), contribution = BigDecimal("8000.00")),
                positions
            )

        assertThat(position.getMoneyValues(Position.In.PORTFOLIO))
            .hasFieldOrPropertyWithValue(PROP_COST_BASIS, expectedCost)
            .hasFieldOrPropertyWithValue(PROP_COST_VALUE, expectedCost)
        assertThat(position.getMoneyValues(Position.In.BASE))
            .hasFieldOrPropertyWithValue(PROP_COST_BASIS, expectedCost)
            .hasFieldOrPropertyWithValue(PROP_COST_VALUE, expectedCost)
    }

    @Test
    fun `should buy nothing when the same balance is stated again`() {
        val portfolio = Portfolio(Constants.TEST, currency = SGD, base = SGD)
        val positions = Positions(portfolio)
        val stated = LocalDate.of(2024, 1, 5)

        listOf("100000", "100000").forEachIndexed { month, balance ->
            accumulator.accumulate(
                balanceTrn(portfolio, cpfPolicyAsset(), BigDecimal(balance))
                    .copy(tradeDate = stated.plusMonths(month.toLong())),
                positions
            )
        }

        val position = positions.positions.values.single()
        assertThat(position.moneyValues.values).allSatisfy {
            assertThat(it.purchases).isEqualByComparingTo("100000")
            assertThat(it.sales).isEqualByComparingTo("0")
            assertThat(it.costBasis).isEqualByComparingTo("100000")
        }
        assertThat(position.periodicCashFlows.cashFlows.map { it.date.toString() to it.amount.toInt() })
            .containsExactly("2024-01-05" to -100000)
    }

    @Test
    fun `should not know what was withdrawn when a lower balance is stated despite a contribution figure`() {
        val portfolio = Portfolio(Constants.TEST, currency = SGD, base = SGD)
        val positions = Positions(portfolio)

        accumulator.accumulate(balanceTrn(portfolio, cpfPolicyAsset(), BigDecimal("250000")), positions)
        val lower = balanceTrn(portfolio, cpfPolicyAsset(), BigDecimal("240000"), contribution = BigDecimal("8000"))
        val position = accumulator.accumulate(lower, positions)

        assertThat(position.moneyValues.values).allSatisfy {
            assertThat(it.costBasis).isNull()
            assertThat(it.sales).isEqualByComparingTo("0")
        }
    }

    @Test
    fun `should earn nothing on an opening balance that only grew by what was added`() {
        val portfolio = Portfolio(Constants.TEST, currency = SGD, base = SGD)
        val positions = Positions(portfolio)
        val opened = LocalDate.of(2024, 1, 5)
        val stated = balanceTrn(portfolio, cpfPolicyAsset(), BigDecimal("88000"))
        val added = balanceTrn(portfolio, cpfPolicyAsset(), BigDecimal("2312.5")).copy(trnType = TrnType.ADD)

        accumulator.accumulate(stated.copy(tradeDate = opened), positions)
        val position = accumulator.accumulate(added.copy(tradeDate = opened.plusMonths(1)), positions)

        val flows = position.periodicCashFlows
        assertThat(flows.cashFlows.map { it.amount }).containsExactly(-88000.0, -2312.5)
        position.getMoneyValues(Position.In.TRADE).marketValue = position.quantityValues.getTotal()
        flows.add(position, opened.plusYears(2))
        assertThat(IrrCalculator(dateUtils = DateUtils()).calculate(flows)).isEqualTo(0.0)
    }

    @Test
    fun `an over-stated contribution is capped at market value so no phantom loss appears`() {
        // If the contribution estimate exceeds the actual balance increase,
        // cost is clamped to market value (gain 0) rather than showing a loss.
        val portfolio = Portfolio(Constants.TEST, currency = SGD, base = SGD)
        val cpfAsset = cpfPolicyAsset()
        val secondBalance = BigDecimal("255000.00")
        val positions = Positions(portfolio)

        accumulator.accumulate(balanceTrn(portfolio, cpfAsset, BigDecimal("250000.00")), positions)
        val position =
            accumulator.accumulate(
                // 9,000 contribution > 5,000 actual increase → cap at MV.
                balanceTrn(portfolio, cpfAsset, secondBalance, contribution = BigDecimal("9000.00")),
                positions
            )

        assertThat(position.getMoneyValues(Position.In.PORTFOLIO))
            .hasFieldOrPropertyWithValue(PROP_COST_BASIS, secondBalance)
            .hasFieldOrPropertyWithValue(PROP_COST_VALUE, secondBalance)
    }

    @Test
    fun `BALANCE with subAccounts captures per-bucket snapshot on position`() {
        // Composite-policy BALANCE (CPF, ILP, generic pension) carries a
        // sub-account map alongside the total. The accumulator must surface
        // it on Position.subAccounts so the holdings UI can render OA / SA /
        // MA / RA breakdown alongside the rolled-up MV.
        val portfolio =
            Portfolio(
                Constants.TEST,
                currency = SGD,
                base = SGD
            )
        val cpfAsset =
            Asset(
                code = RUBY_CPF,
                id = RUBY_CPF,
                name = "Ruby CPF",
                market = Market("PRIVATE"),
                priceSymbol = RUBY_CPF,
                category = AssetCategory.POLICY
            )
        val subAccounts =
            mapOf(
                "OA" to BigDecimal("145000"),
                "SA" to BigDecimal("78000"),
                "MA" to BigDecimal("58000"),
                "RA" to BigDecimal("0")
            )
        val trn =
            Trn(
                trnType = TrnType.BALANCE,
                asset = cpfAsset,
                quantity = BigDecimal("281000"),
                tradeAmount = BigDecimal("281000"),
                cashCurrency = SGD,
                tradeCurrency = SGD,
                tradeCashRate = BigDecimal.ONE,
                tradeBaseRate = BigDecimal.ONE,
                tradePortfolioRate = BigDecimal.ONE,
                portfolio = portfolio,
                subAccounts = subAccounts
            )

        val position = accumulator.accumulate(trn, Positions(portfolio))

        assertThat(position.subAccounts).containsExactlyInAnyOrderEntriesOf(subAccounts)
    }

    @Test
    fun `composite ADD accrues sub-account balances onto the BALANCE snapshot`() {
        // A CPF payslip contribution posts as an ADD carrying its own per-bucket
        // split. ADD maps to BuyBehaviour, which must accrue that split onto the
        // existing sub-account balances — not only the rolled-up total —
        // otherwise the Medisave healthcare reserve under-reports.
        val portfolio =
            Portfolio(
                Constants.TEST,
                currency = SGD,
                base = SGD
            )
        val cpfAsset =
            Asset(
                code = RUBY_CPF,
                id = RUBY_CPF,
                name = "Ruby CPF",
                market = Market("PRIVATE"),
                priceSymbol = RUBY_CPF,
                category = AssetCategory.POLICY
            )
        val positions = Positions(portfolio)
        accumulator.accumulate(
            Trn(
                trnType = TrnType.BALANCE,
                asset = cpfAsset,
                quantity = BigDecimal("68000"),
                tradeAmount = BigDecimal("68000"),
                cashCurrency = SGD,
                tradeCurrency = SGD,
                tradeCashRate = BigDecimal.ONE,
                tradeBaseRate = BigDecimal.ONE,
                tradePortfolioRate = BigDecimal.ONE,
                portfolio = portfolio,
                subAccounts =
                    mapOf(
                        "OA" to BigDecimal("30000"),
                        "SA" to BigDecimal("20000"),
                        "MA" to BigDecimal("18000")
                    )
            ),
            positions
        )
        val position =
            accumulator.accumulate(
                Trn(
                    trnType = TrnType.ADD,
                    asset = cpfAsset,
                    quantity = BigDecimal("2312.50"),
                    tradeAmount = BigDecimal("2312.50"),
                    cashCurrency = SGD,
                    tradeCurrency = SGD,
                    tradeCashRate = BigDecimal.ONE,
                    tradeBaseRate = BigDecimal.ONE,
                    tradePortfolioRate = BigDecimal.ONE,
                    portfolio = portfolio,
                    subAccounts =
                        mapOf(
                            "OA" to BigDecimal("1312.81"),
                            "SA" to BigDecimal("437.29"),
                            "MA" to BigDecimal("562.40")
                        )
                ),
                positions
            )

        assertThat(position.subAccounts)
            .containsEntry("OA", BigDecimal("31312.81"))
            .containsEntry("SA", BigDecimal("20437.29"))
            .containsEntry("MA", BigDecimal("18562.40"))
    }

    private fun cashTrn(
        trnType: TrnType,
        amount: String,
        day: Int
    ) = Trn(
        trnType = trnType,
        asset = Constants.nzdCashBalance,
        quantity = BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        tradeDate = LocalDate.of(2026, 1, day)
    )

    @Test
    fun `cash BALANCE should replace the balance built by earlier deposits and withdrawals`() {
        val positions = Positions()
        accumulator.accumulate(cashTrn(TrnType.DEPOSIT, "1000", 1), positions)
        accumulator.accumulate(cashTrn(TrnType.WITHDRAWAL, "300", 2), positions)
        val position = accumulator.accumulate(cashTrn(TrnType.BALANCE, "5000", 3), positions)

        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo("5000")
        // 1,000 paid in, then the 4,300 the account turned out to hold beyond the 700 known of.
        assertThat(position.getMoneyValues(Position.In.TRADE).purchases).isEqualByComparingTo("5300")

        accumulator.accumulate(cashTrn(TrnType.WITHDRAWAL, "200", 4), positions)
        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo("4800")
    }

    @Test
    fun `BALANCE should replace a quantity adjustment left by an earlier split`() {
        val positions = Positions()
        val position = accumulator.accumulate(cashTrn(TrnType.DEPOSIT, "1000", 1), positions)
        position.quantityValues =
            QuantityValues(
                sold = position.quantityValues.sold,
                purchased = position.quantityValues.purchased,
                adjustment = BigDecimal("1000")
            )

        accumulator.accumulate(cashTrn(TrnType.BALANCE, "5000", 2), positions)

        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo("5000")
    }
}