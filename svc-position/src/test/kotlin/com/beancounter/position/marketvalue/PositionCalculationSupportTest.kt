package com.beancounter.position.marketvalue

import com.beancounter.common.model.Currency
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class PositionCalculationSupportTest {
    private lateinit var calculationSupport: PositionCalculationSupport

    @BeforeEach
    fun setup() {
        calculationSupport = PositionCalculationSupport()
    }

    @Test
    fun `should calculate trade money values correctly`() {
        // Given
        val position = TestHelpers.createTestPosition()

        // When
        val result = calculationSupport.calculateTradeMoneyValues(position)

        // Then
        assertThat(result).isNotNull()
        assertThat(result.currency).isEqualTo(USD)
    }

    @Test
    fun `should calculate base money values correctly`() {
        // Given
        val position = TestHelpers.createTestPosition()
        val baseCurrency = USD

        // When
        val result = calculationSupport.calculateBaseMoneyValues(position, baseCurrency)

        // Then
        assertThat(result).isNotNull()
        assertThat(result.currency).isEqualTo(USD)
    }

    @Test
    fun `should calculate portfolio money values correctly`() {
        // Given
        val position = TestHelpers.createTestPosition()
        val portfolioCurrency = USD

        // When
        val result = calculationSupport.calculatePortfolioMoneyValues(position, portfolioCurrency)

        // Then
        assertThat(result).isNotNull()
        assertThat(result.currency).isEqualTo(USD)
    }

    /**
     * A foreign holding: 5 VOO valued USD 3,482 in a portfolio whose base and
     * reporting currency is SGD, where the same holding is SGD 4,462.53 of an
     * SGD 248,065.03 portfolio.
     */
    private fun foreignHolding(): MoneyValuesGroup =
        MoneyValuesGroup(
            tradeMoneyValues = MoneyValues(USD).apply { marketValue = BigDecimal("3482.00") },
            baseMoneyValues = MoneyValues(SGD).apply { marketValue = BigDecimal("4462.53") },
            portfolioMoneyValues = MoneyValues(SGD).apply { marketValue = BigDecimal("4462.53") }
        )

    @Test
    fun `weight is the same-currency ratio, not a trade value over a mixed-currency total`() {
        // Given — the trade total sums market values across every trade currency
        // the portfolio holds, so it is not a currency at all and cannot be a
        // denominator.
        val moneyValues = foreignHolding()

        // When
        calculationSupport.assignWeights(moneyValues, totals(trade = "245867.22").apply { isMixedCurrencies = true })

        // Then — 4,462.53 / 248,065.03 SGD, not 3,482 USD / 245,867.22 "SGD".
        assertThat(moneyValues.weights()).containsOnly(BigDecimal("0.017989"))
    }

    @Test
    fun `should weigh in the one trade currency anything is worth something in when base is not known`() {
        val moneyValues = foreignHolding().also { it.baseMoneyValues.marketValue = null }
        val positions = totals(trade = "6964.00", base = null).apply { isMixedCurrencies = true }
        positions.totals.getValue(Position.In.BASE).leftOut =
            listOf(LeftOut("VOO", "VOO", null, LeftOut.Reason.NO_RATE))
        val holding = { code: String, worth: String? ->
            TestHelpers.createTestPosition(TestHelpers.createTestAsset(code, "US")).also {
                it.moneyValues[Position.In.TRADE] =
                    MoneyValues(Currency(code)).apply { marketValue = worth?.let(::BigDecimal) }
            }
        }
        positions.positions["held"] = holding("USD", "6964.00")
        positions.positions["sold"] = holding("EUR", "0")

        calculationSupport.assignWeights(moneyValues, positions)
        assertThat(moneyValues.tradeMoneyValues.weight).isEqualByComparingTo("0.5")

        positions.positions["other"] = holding("GBP", "10")
        calculationSupport.assignWeights(moneyValues, positions)
        assertThat(moneyValues.tradeMoneyValues.weight).isNull()
    }

    @Test
    fun `should give no weight in holdings that add up to nothing or less`() {
        listOf("0", "-250").forEach { total ->
            val moneyValues = foreignHolding()

            calculationSupport.assignWeights(moneyValues, totals(base = total))

            assertThat(moneyValues.weights()).containsOnlyNulls()
        }
    }

    @Test
    fun `every bucket carries the same weight because a weight is dimensionless`() {
        val moneyValues = foreignHolding()

        // Each view's own rounding would make them differ.
        calculationSupport.assignWeights(moneyValues, totals(trade = "193557.28", portfolio = "248060.00"))

        assertThat(moneyValues.weights()).containsOnly(BigDecimal("0.017989"))
    }

    @Test
    fun `should weigh by its own total in a view that leaves out other holdings than the base view`() {
        val moneyValues = foreignHolding().also { it.baseMoneyValues.marketValue = null }
        val totals = totals(trade = "6964.00", base = null, portfolio = "17850.12")
        totals.totals.getValue(Position.In.BASE).leftOut =
            listOf(LeftOut("VOO", "VOO", null, LeftOut.Reason.NO_RATE))

        calculationSupport.assignWeights(moneyValues, totals)

        assertThat(moneyValues.tradeMoneyValues.weight).isEqualByComparingTo("0.5")
        assertThat(moneyValues.portfolioMoneyValues.weight).isEqualByComparingTo("0.25")
        assertThat(moneyValues.baseMoneyValues.weight).isNull()
    }

    private fun MoneyValuesGroup.weights() =
        listOf(tradeMoneyValues, baseMoneyValues, portfolioMoneyValues).map { it.weight }

    private fun totals(
        trade: String = "100",
        base: String? = "248065.03",
        portfolio: String = "248065.03"
    ) = Positions().apply {
        setTotal(Position.In.TRADE, Totals(USD, marketValue = BigDecimal(trade)))
        setTotal(Position.In.BASE, Totals(SGD, marketValue = base?.let(::BigDecimal)))
        setTotal(Position.In.PORTFOLIO, Totals(SGD, marketValue = BigDecimal(portfolio)))
    }

    @Test
    fun `should calculate ROI correctly`() {
        // Given
        val moneyValues =
            MoneyValues(USD).apply {
                marketValue = BigDecimal("1000.00")
                purchases = BigDecimal("800.00")
                sales = BigDecimal("200.00")
                totalGain = BigDecimal("400.00")
            }

        // When
        val result = calculationSupport.calculateRoi(moneyValues)

        // Then — total gain over capital deployed: 400 / 800 = 0.50 (sales do not reduce the basis).
        assertThat(result).isEqualByComparingTo(BigDecimal("0.50"))
    }

    @Test
    fun `should calculate portfolio ROI correctly`() {
        // Given
        val totals =
            Totals(USD).apply {
                marketValue = BigDecimal("1000.00")
                purchases = BigDecimal("800.00")
                sales = BigDecimal("200.00")
                gain = BigDecimal("400.00")
            }

        // When
        val result = calculationSupport.calculatePortfolioRoi(totals)

        // Then — portfolio gain over capital deployed: 400 / 800 = 0.50 (same basis as position ROI).
        assertThat(result).isEqualByComparingTo(BigDecimal("0.50"))
    }

    @Test
    fun `should record the returns of a holding`() {
        val moneyValues = MoneyValues(USD)

        calculationSupport.recordReturns(moneyValues, BigDecimal("0.15"), BigDecimal("0.12"))

        assertThat(moneyValues.roi).isEqualByComparingTo("0.15")
        assertThat(moneyValues.irr).isEqualByComparingTo("0.12")
    }
}