package com.beancounter.marketdata.cash.ladder

import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Market
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.common.utils.PortfolioUtils.Companion.getPortfolio
import com.beancounter.marketdata.Constants.Companion.NYSE
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.LocalDate

/** What each entry did to an account and what it then held, as svc-position accumulates it. */
class AccountLedgerTest {
    private val bank = getTestAsset(Market("CASH"), "BANK")
    private val other = getTestAsset(NYSE, "OTHER")
    private val today = LocalDate.of(2026, 3, 20)

    private fun trn(
        type: TrnType,
        quantity: String = "0",
        cashAmount: String = "0",
        tradeAmount: String = "0",
        asset: Asset = bank,
        date: LocalDate = today,
        id: String = "id",
        callerRef: CallerRef = CallerRef()
    ) = Trn(
        id = id,
        trnType = type,
        tradeDate = date,
        asset = asset,
        cashAsset = bank,
        quantity = BigDecimal(quantity),
        cashAmount = BigDecimal(cashAmount),
        tradeAmount = BigDecimal(tradeAmount),
        portfolio = getPortfolio(),
        callerRef = callerRef
    )

    /** Newest first: "cash balance" per entry. */
    private fun ledger(vararg trns: Trn): List<String> =
        AccountLedger(bank.id, trns.toList()).entries.map { "${it.cash.toPlainString()} ${it.balance.toPlainString()}" }

    @ParameterizedTest
    @CsvSource(
        "DEPOSIT, 40, 1, 40",
        "WITHDRAWAL, 40, 1, -40",
        "DEDUCTION, -40, 1, -40",
        "INCOME, 1, 40, 40",
        "DIVI, 1, -40, 40",
        "SELL, 1, 40, 40",
        "BUY, 1, 40, -40",
        "EXPENSE, 1, 40, -40",
        "ADD, 1, 40, 0",
        "SPLIT, 2, 40, 0",
        "COST_ADJUST, 1, 40, 0"
    )
    fun `should take the amount from the field its type keeps it in and the sign from its type`(
        type: TrnType,
        quantity: String,
        cashAmount: String,
        moved: String
    ) {
        assertThat(CashMovement.of(bank.id, trn(type, quantity, cashAmount))).isEqualByComparingTo(moved)
    }

    @ParameterizedTest
    @CsvSource("INCOME, -40", "DIVI, -40", "EXPENSE, 40", "DEDUCTION, 40")
    fun `should move the account the other way for a reversal`(
        type: TrnType,
        moved: String
    ) {
        listOf("40", "-40").forEach {
            assertThat(CashMovement.of(bank.id, trn(type, quantity = it, cashAmount = it, tradeAmount = "-40")))
                .isEqualByComparingTo(moved)
        }
    }

    @Test
    fun `should count income in the account's currency not the trade's`() {
        val income = trn(TrnType.INCOME, "1", cashAmount = "67.50", tradeAmount = "50")

        assertThat(CashMovement.of(bank.id, income)).isEqualByComparingTo("67.50")
    }

    @Test
    fun `should credit an FX purchase into the account and debit one paid from it`() {
        assertThat(CashMovement.of(bank.id, trn(TrnType.FX_BUY, "200", "-260"))).isEqualByComparingTo("200")
        assertThat(CashMovement.of(bank.id, trn(TrnType.FX_BUY, "50", "-70", asset = other)))
            .isEqualByComparingTo("-70")
    }

    @Test
    fun `should take the cash amount of a deduction on a holding the account pays for`() {
        val fee = trn(TrnType.DEDUCTION, "600", cashAmount = "-5.72", tradeAmount = "600", asset = other)

        assertThat(CashMovement.of(bank.id, fee)).isEqualByComparingTo("-5.72")
    }

    @Test
    fun `should not move the account for a deposit to another one`() {
        assertThat(CashMovement.of(bank.id, trn(TrnType.DEPOSIT, "40", "40", asset = other))).isEqualByComparingTo("0")
    }

    @Test
    fun `should restart from each balance set on the account`() {
        assertThat(
            ledger(
                trn(TrnType.WITHDRAWAL, "-40"),
                trn(TrnType.BALANCE, tradeAmount = "500"),
                trn(TrnType.DEPOSIT, "10"),
                trn(TrnType.BALANCE, tradeAmount = "300"),
                trn(TrnType.DEPOSIT, "1000")
            )
        ).containsExactly("-40 460", "190 500", "10 310", "-700 300", "1000 1000")
    }

    @Test
    fun `should take the units of a balance that states no amount`() {
        assertThat(ledger(trn(TrnType.BALANCE, quantity = "500"), trn(TrnType.DEPOSIT, "10")))
            .containsExactly("490 500", "10 10")
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-120.50"])
    fun `should restart from an account set to zero or overdrawn`(set: String) {
        val balances =
            AccountLedger(
                bank.id,
                listOf(
                    trn(TrnType.DEPOSIT, "10"),
                    trn(TrnType.BALANCE, tradeAmount = set),
                    trn(TrnType.DEPOSIT, "1000")
                )
            ).entries.map { it.balance }

        assertThat(balances[0]).isEqualByComparingTo(BigDecimal(set) + BigDecimal.TEN)
        assertThat(balances[1]).isEqualByComparingTo(set)
    }

    @Test
    fun `should ignore a balance set on another asset`() {
        assertThat(
            ledger(trn(TrnType.BALANCE, tradeAmount = "9000", asset = other), trn(TrnType.DEPOSIT, "1000"))
        ).containsExactly("0 1000", "1000 1000")
    }

    @Test
    fun `should hold nothing without entries`() {
        assertThat(AccountLedger(bank.id, emptyList()).balance).isEqualByComparingTo("0")
    }

    private fun trade(
        n: String,
        date: LocalDate = today
    ) = trn(TrnType.BUY, date = date, id = "t$n", callerRef = CallerRef("BC", "20260320", "c$n"))

    private fun leg(
        n: String,
        date: LocalDate = today
    ) = trn(TrnType.DEPOSIT, date = date, id = "l$n", callerRef = CallerRef("BC-AUTO", "c$n", "leg$n"))

    private fun ordered(vararg trns: Trn): List<String> = LadderOrder.withLegsByTrade(trns.toList()).map { it.id }

    @Test
    fun `should put each leg above its trade when the legs were posted together`() {
        assertThat(ordered(leg("3"), leg("2"), leg("1"), trade("3"), trade("2"), trade("1")))
            .containsExactly("l3", "t3", "l2", "t2", "l1", "t1")
    }

    @Test
    fun `should keep other rows where they were`() {
        val plain = trn(TrnType.DEPOSIT, id = "d1")
        val between = trn(TrnType.DEPOSIT, id = "d2")

        assertThat(ordered(plain, leg("1"), between, trade("1"))).containsExactly("d1", "d2", "l1", "t1")
    }

    @Test
    fun `should list a leg once when two trades share its reference`() {
        val twin = trn(TrnType.BUY, id = "t1b", callerRef = CallerRef("IMPORT", "x", "c1"))

        assertThat(ordered(leg("1"), trade("1"), twin)).containsExactly("t1", "l1", "t1b")
    }

    @Test
    fun `should put a leg above the trade it names when two trades share its reference`() {
        val twin = trn(TrnType.BUY, id = "t1b", callerRef = CallerRef("IMPORT", "x", "c1"))
        val twinLeg = leg("1").copy(id = "l1b").apply { settlesTrnId = "t1b" }
        val firstLeg = leg("1").apply { settlesTrnId = "t1" }
        val gone = leg("1").copy(id = "l9").apply { settlesTrnId = "t9" }

        assertThat(ordered(twinLeg, firstLeg, gone, trade("1"), twin)).containsExactly("l9", "l1", "t1", "l1b", "t1b")
    }

    @Test
    fun `should keep a balance above the legs of the trade it was edited from`() {
        val balance =
            trn(TrnType.BALANCE, tradeAmount = "500", id = "b1", callerRef = CallerRef("BC", "20260320", "c1"))

        assertThat(ordered(balance, leg("1"), trade("2"))).containsExactly("b1", "l1", "t2")
    }

    @Test
    fun `should not move a leg to another day or without its trade`() {
        val between = trn(TrnType.DEPOSIT, id = "d1", date = today)

        assertThat(ordered(leg("1"), between, trade("1", today.minusDays(1)))).containsExactly("l1", "d1", "t1")
        assertThat(ordered(leg("9"), between, trade("1"))).containsExactly("l9", "d1", "t1")
    }
}