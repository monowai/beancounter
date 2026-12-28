package com.beancounter.common.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal

class TrnDirectionTest {
    private val asset = Asset("FLAT", id = "FLAT", market = Market("PRIVATE", currencyId = "USD"))

    private fun trn(
        type: TrnType,
        tradeAmount: String,
        cashAmount: String = "0"
    ) = Trn(
        trnType = type,
        asset = asset,
        tradeAmount = BigDecimal(tradeAmount),
        cashAmount = BigDecimal(cashAmount)
    )

    @ParameterizedTest
    @CsvSource("INCOME, 5", "DIVI, 5", "EXPENSE, -5", "DEDUCTION, -5")
    fun `should move cash the other way for a reversal, whichever way its amount is signed`(
        type: TrnType,
        cash: BigDecimal
    ) {
        listOf("5", "-5").map { BigDecimal(it) }.forEach { amount ->
            assertThat(trn(type, "5").signed(amount)).isEqualByComparingTo(cash)
            assertThat(trn(type, "-5").signed(amount)).isEqualByComparingTo(cash.negate())
        }
    }

    @ParameterizedTest
    @CsvSource("INCOME, 5", "DIVI, 5", "EXPENSE, -5", "DEDUCTION, -5")
    fun `should not take a cash amount alone for a reversal, as sources sign it either way`(
        type: TrnType,
        cash: BigDecimal
    ) {
        listOf(cash, cash.negate()).forEach { assertThat(trn(type, "0", "$it").signed(it)).isEqualByComparingTo(cash) }
    }

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["INCOME", "DIVI", "EXPENSE", "DEDUCTION"], mode = EnumSource.Mode.EXCLUDE)
    fun `should give every other type one direction`(type: TrnType) {
        assertThat(trn(type, "-5", "-5").isReversal).isFalse()
        assertThat(trn(type, "-5").signed(BigDecimal(5))).isEqualByComparingTo(trn(type, "5").signed(BigDecimal(5)))
    }
}