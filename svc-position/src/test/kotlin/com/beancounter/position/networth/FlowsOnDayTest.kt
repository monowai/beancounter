package com.beancounter.position.networth

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Currency
import com.beancounter.common.model.DayFlows
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.CashUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.irr.valued
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The day's money in and out is what crossed the edge of the portfolio on the day it is valued. What its
 * holdings and its cash earn or cost inside it is not.
 */
class FlowsOnDayTest {
    private val portfolio = TestHelpers.createTestPortfolio("flows-pf", currencyCode = "USD", baseCurrency = "USD")
    private val dollars = cash("USD")
    private val share = TestHelpers.createTestAsset("SHARE", "NYSE")
    private val pension =
        TestHelpers.createTestAsset("PENSION", "PRIVATE").apply {
            assetCategory = AssetCategory(AssetCategory.POLICY, "Policy")
        }
    private val before = VALUED_ON.minusMonths(1)

    @Test
    fun `should count money paid in and out, and a tax or a cost taken from cash`() {
        assertFlows("100", "0", onCash(TrnType.DEPOSIT, "100"))
        assertFlows("0", "-30", onCash(TrnType.WITHDRAWAL, "30"))
        assertFlows("0", "-10", onCash(TrnType.DEDUCTION, "10"))
        assertFlows("0", "-20", onCash(TrnType.EXPENSE, "20"))
    }

    @Test
    fun `should not count interest on cash, nor what a holding earned or cost in an account`() {
        assertFlows("0", "0", onCash(TrnType.INCOME, "50"))
        listOf(TrnType.BUY, TrnType.DIVI, TrnType.INCOME, TrnType.EXPENSE).forEach { type ->
            assertFlows("0", "0", on(share, type, "10").copy(cashAsset = dollars, cashAmount = BigDecimal("10")))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "BUY, 32745.56, 0",
        "SELL, 0, -32745.56",
        "DIVI, 0, -32745.56",
        "INCOME, 0, -32745.56",
        "EXPENSE, 32745.56, 0"
    )
    fun `should take what no account settled as money from or to outside`(
        type: TrnType,
        inflow: String,
        outflow: String
    ) {
        val held = on(share, TrnType.BUY, "1000", before)
        val inEuros =
            on(share, type, "40000").copy(tradeCurrency = Currency("EUR"), tradePortfolioRate = BigDecimal("0.818639"))

        assertFlows(inflow, outflow, held, inEuros)
    }

    @Test
    fun `should not know the money moved at a rate nobody stated`() {
        val unknown =
            on(share, TrnType.BUY, "40000")
                .copy(tradeCurrency = Currency("EUR"), tradePortfolioRate = BigDecimal.ZERO)

        assertThat(flows(unknown, onCash(TrnType.DEPOSIT, "100"))).isEqualTo(DayFlows(null, null))
    }

    @Test
    fun `should leave no money moved by a dividend taken back the same day`() {
        val pair = arrayOf(on(share, TrnType.DIVI, "100"), on(share, TrnType.DIVI, "-100"))

        assertThat(flows(*pair).isZero()).isTrue()
    }

    @Test
    fun `should count currency bought with no account to pay for it as money in`() {
        assertFlows("500", "0", onCash(TrnType.FX_BUY, "500"))
    }

    @Test
    fun `should know which trade of another portfolio cash was moved for`() {
        val leg =
            onCash(
                TrnType.WITHDRAWAL,
                "30"
            ).copy(callerRef = CallerRef(CallerRef.AUTO_SETTLE, "trade-1", "leg-1"))
        val imported = onCash(TrnType.WITHDRAWAL, "30").copy(callerRef = CallerRef("BANK", "batch-1", "line-1"))

        val moved = valued(portfolio, listOf(leg, imported), mapOf(dollars to "1")).crossings

        assertThat(moved.map { it.funds }).containsExactly("trade-1", null)
    }

    @Test
    fun `should not count what moved the day before`() {
        assertFlows("0", "0", onCash(TrnType.DEPOSIT, "100", before))
        assertFlows("5", "0", onCash(TrnType.DEPOSIT, "100", before), onCash(TrnType.DEPOSIT, "5"))
    }

    @Test
    fun `should count units moved in or out at what they are worth that day`() {
        val held = on(share, TrnType.BUY, "1000", before)

        assertFlows("800", "0", held, on(share, TrnType.ADD, "300"))
        assertFlows("0", "-800", held, on(share, TrnType.REDUCE, "300"))
        assertThat(flows(held, on(share, TrnType.ADD, "300"), closes = emptyMap())).isEqualTo(DayFlows(null, null))
    }

    @Test
    fun `should count the change that stating a cash balance makes`() {
        val opened = onCash(TrnType.BALANCE, "1000", before)

        assertFlows("200", "0", opened, onCash(TrnType.BALANCE, "1200"))
        assertFlows("100", "-400", opened, onCash(TrnType.DEPOSIT, "100"), onCash(TrnType.BALANCE, "700"))
        assertFlows("0", "0", opened, onCash(TrnType.BALANCE, "1000"))
    }

    @Test
    fun `should count what a pension is opened with, but not guess what was paid into one stated again`() {
        val opened = on(pension, TrnType.BALANCE, "1000")
        val restated = arrayOf(opened.copy(tradeDate = before), on(pension, TrnType.BALANCE, "1500"))

        assertFlows("1000", "0", opened)
        assertThat(flows(*restated)).isEqualTo(DayFlows(null, null))
        assertFlows("100", "0", *restated, onCash(TrnType.DEPOSIT, "100"))
        assertFlows("0", "0", *restated, on(share, TrnType.BUY, "1000", before))
    }

    @Test
    fun `should not know the money moved when all that is held is left out of performance, on that day or before`() {
        val plan = TestHelpers.createTestAsset("PLAN", "PRIVATE").apply { assetCategory = pension.assetCategory }
        val leftOutBefore =
            arrayOf(
                on(plan, TrnType.BALANCE, "1000", before.minusDays(9)),
                on(plan, TrnType.BALANCE, "1500", before)
            )
        val restated = arrayOf(on(pension, TrnType.BALANCE, "1000", before), on(pension, TrnType.BALANCE, "1500"))

        assertThat(flows(*leftOutBefore, *restated)).isEqualTo(DayFlows(null, null))
        assertFlows("100", "0", *leftOutBefore, *restated, onCash(TrnType.DEPOSIT, "100"))
        assertFlows("0", "0", *leftOutBefore)
    }

    @Test
    fun `should not know the side on which only units without a price moved, beside money on the other`() {
        val held = on(share, TrnType.BUY, "1000", before)
        val added = on(share, TrnType.ADD, "300")
        val moved = { trns: List<Trn> -> flows(held, *trns.toTypedArray(), closes = mapOf(dollars to "1")) }

        val beside = moved(listOf(added, onCash(TrnType.WITHDRAWAL, "30")))
        assertThat(beside.inflow).isNull()
        assertThat(beside.outflow).isEqualByComparingTo("-30")
        val removed = moved(listOf(added.copy(trnType = TrnType.REDUCE), onCash(TrnType.DEPOSIT, "30")))
        assertThat(removed.inflow).isEqualByComparingTo("30")
        assertThat(removed.outflow).isNull()
        val sameSide = moved(listOf(added, onCash(TrnType.DEPOSIT, "30")))
        assertThat(sameSide.inflow).isEqualByComparingTo("30")
        assertThat(sameSide.outflow).isEqualByComparingTo("0")
    }

    private fun assertFlows(
        inflow: String,
        outflow: String,
        vararg trns: Trn
    ) = with(flows(*trns)) {
        assertThat(this.inflow).isEqualByComparingTo(inflow)
        assertThat(this.outflow).isEqualByComparingTo(outflow)
    }

    private fun flows(
        vararg trns: Trn,
        closes: Map<Asset, String> = mapOf(share to "80", pension to "1", dollars to "1")
    ): DayFlows {
        val assets = trns.flatMap { listOfNotNull(it.asset, it.cashAsset) }
        return valued(portfolio, trns.toList(), closes.filterKeys { it in assets }).flowsOnDay
    }

    private fun cash(code: String) =
        TestHelpers.createTestAsset(code, "CASH").apply {
            assetCategory = AssetCategory(AssetCategory.CASH, "Cash")
            check(CashUtils().isCash(this))
        }

    private fun onCash(
        type: TrnType,
        amount: String,
        date: LocalDate = VALUED_ON
    ) = on(dollars, type, amount, date).copy(quantity = BigDecimal(amount))

    private fun on(
        asset: Asset,
        type: TrnType,
        amount: String,
        date: LocalDate = VALUED_ON
    ) = Trn(
        trnType = type,
        tradeDate = date,
        asset = asset,
        quantity = if (asset == share) BigDecimal.TEN else BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        portfolio = portfolio
    )
}