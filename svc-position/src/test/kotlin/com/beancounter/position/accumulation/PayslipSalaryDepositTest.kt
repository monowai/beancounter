package com.beancounter.position.accumulation

import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.TEST
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A payslip's legs as svc-data stores them, accumulated into the bank account they name: the
 * salary is a DEPOSIT, so the balance is the net pay and the account earns no income. The same
 * salary recorded as INCOME credited the same cash, which is what the migration relies on.
 */
@SpringBootTest(classes = [Accumulator::class])
class PayslipSalaryDepositTest {
    @Autowired
    private lateinit var accumulator: Accumulator

    private val portfolio = Portfolio(TEST, currency = SGD, base = SGD)
    private val payDate: LocalDate = LocalDate.of(2026, 11, 25)
    private val bank: Asset =
        Asset.of(
            AssetInput.toAccount(SGD, "SGD-SALARY", "Salary account", "test-user"),
            market = Market("PRIVATE")
        )

    /** A cash leg in the stored shape: signed quantity at price 1, settling to the account itself. */
    private fun leg(
        type: TrnType,
        amount: String
    ): Trn {
        val signed = if (TrnType.isCashCredited(type)) BigDecimal(amount) else BigDecimal(amount).negate()
        return Trn(
            trnType = type,
            asset = bank,
            quantity = if (TrnType.isCash(type)) signed else BigDecimal(amount),
            price = BigDecimal.ONE,
            tradeAmount = BigDecimal(amount),
            tradeCurrency = SGD,
            tradeDate = payDate,
            cashAsset = bank,
            cashCurrency = SGD,
            cashAmount = signed,
            tradeBaseRate = BigDecimal.ONE,
            tradePortfolioRate = BigDecimal.ONE,
            tradeCashRate = BigDecimal.ONE,
            portfolio = portfolio
        )
    }

    private fun paid(salaryType: TrnType): Position {
        val positions = Positions(portfolio)
        listOf(leg(salaryType, "10000"), leg(TrnType.DEDUCTION, "2000"), leg(TrnType.DEDUCTION, "500"))
            .forEach { accumulator.accumulate(it, positions) }
        assertThat(positions.positions).hasSize(1)
        return positions.getOrCreate(bank)
    }

    private fun income(position: Position): List<BigDecimal?> =
        Position.In.entries.map { position.getMoneyValues(it, SGD).dividends }

    @Test
    fun `should leave the net pay in the account and no income on it when the salary is a deposit`() {
        val position = paid(TrnType.DEPOSIT)

        assertThat(position.quantityValues.getTotal()).isEqualByComparingTo("7500")
        assertThat(income(position)).allSatisfy { assertThat(it).isEqualByComparingTo("0") }
    }

    @Test
    fun `should credit the same cash as the salary did when it was income`() {
        val asIncome = paid(TrnType.INCOME)

        assertThat(
            asIncome.quantityValues.getTotal()
        ).isEqualByComparingTo(paid(TrnType.DEPOSIT).quantityValues.getTotal())
        assertThat(income(asIncome)).allSatisfy { assertThat(it).isEqualByComparingTo("10000") }
    }
}