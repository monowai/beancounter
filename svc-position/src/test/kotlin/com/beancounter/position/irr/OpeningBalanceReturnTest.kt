package com.beancounter.position.irr

import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.position.Constants.Companion.USD
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.time.LocalDate

/** Returns of a holding whose size was set by a BALANCE, which moves no cash. */
class OpeningBalanceReturnTest {
    private val policy =
        Asset("POLICY", id = "POLICY", market = Market("PRIVATE", currencyId = "USD"), category = "POLICY")
    private val portfolio = Portfolio("P", currency = USD, base = USD)

    private fun trn(
        type: TrnType,
        amount: String,
        date: LocalDate
    ) = Trn(
        trnType = type,
        asset = policy,
        quantity = BigDecimal(amount),
        tradeDate = date,
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        portfolio = portfolio
    )

    private fun valuedAtOne(vararg trns: Trn): MoneyValues =
        valued(portfolio, trns.toList(), mapOf(policy to "1")).getOrThrow(policy).getMoneyValues(Position.In.TRADE)

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["EXPENSE", "DEDUCTION"])
    fun `should lower the return of a holding opened by a balance by what it cost to hold`(type: TrnType) {
        val opened = VALUED_ON.minusDays(365)

        val after =
            valuedAtOne(
                trn(TrnType.BALANCE, "10000", opened),
                trn(type, "500", VALUED_ON.minusDays(184))
            )

        assertThat(after.totalGain).isEqualByComparingTo("-500")
        // 10,000 paid at the start and 500 half way through, for 10,000 at the end.
        assertThat(after.irr?.toDouble()).isCloseTo(-0.0488, within(0.0005))
    }

    @Test
    fun `should start a new holding when one closed by a zero balance is bought again`() {
        val after =
            valuedAtOne(
                trn(TrnType.BUY, "1000", VALUED_ON.minusYears(3)),
                trn(TrnType.BALANCE, "0", VALUED_ON.minusYears(2)),
                trn(TrnType.BUY, "1000", VALUED_ON.minusYears(1))
            )

        assertThat(after.irr).isEqualByComparingTo("0")
        assertThat(after.lifetimeIrr).isNegative()
    }
}