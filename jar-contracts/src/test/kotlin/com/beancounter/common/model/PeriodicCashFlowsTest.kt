package com.beancounter.common.model

import com.beancounter.common.utils.AssetUtils
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A transaction's cash flow is dated when its cost was paid.
 */
class PeriodicCashFlowsTest {
    private val asset = AssetUtils.getTestAsset(Market("US"), "BRK.B")
    private val recordDate = LocalDate.of(2026, 11, 18)
    private val heldSince = LocalDate.of(2016, 11, 18)

    private fun add(costDate: LocalDate?) =
        Trn(
            trnType = TrnType.ADD,
            asset = asset,
            quantity = BigDecimal.TEN,
            tradeDate = recordDate,
            tradeAmount = BigDecimal("1157.10"),
            costDate = costDate
        )

    @Test
    fun `should date the cash flow at the cost date when there is one`() {
        val flows = PeriodicCashFlows().apply { add(add(heldSince)) }

        assertThat(flows.cashFlows).containsExactly(CashFlow(-1157.10, heldSince))
    }

    @Test
    fun `should date the cash flow at the trade date when there is no cost date`() {
        val flows = PeriodicCashFlows().apply { add(add(null)) }

        assertThat(flows.cashFlows).containsExactly(CashFlow(-1157.10, recordDate))
    }

    @Test
    fun `should ignore a cost date on anything but an add`() {
        val buy = add(heldSince).copy(trnType = TrnType.BUY)
        val flows = PeriodicCashFlows().apply { add(buy) }

        assertThat(flows.cashFlows).containsExactly(CashFlow(-1157.10, recordDate))
    }

    @Test
    fun `should carry the cost date through the transaction json`() {
        val json = objectMapper.writeValueAsString(add(heldSince))

        assertThat(json).contains("\"costDate\":\"2016-11-18\"")
        assertThat(objectMapper.readValue(json, Trn::class.java).costDate).isEqualTo(heldSince)
    }

    @Test
    fun `should net each day to nothing when what moved cancels out`() {
        val flows = PeriodicCashFlows()
        flows.cashFlows +=
            listOf(-0.1, -0.2, 0.3).map { CashFlow(it, heldSince) } +
            // Worth more digits than a cash flow keeps: the cents still count and the trace does not.
            listOf(-184_071_523.123456789, 180_000_000.0, 4_071_523.123456789).map { CashFlow(it, recordDate) } +
            listOf(-241_262_072.99, 241_262_073.0).map { CashFlow(it, recordDate.plusDays(1)) }

        assertThat(flows.netByDay().values.map { it.signum() }).containsExactly(0, 0, 1)
        assertThat(flows.netByDay()[recordDate.plusDays(1)]).isEqualByComparingTo("0.01")
    }

    private fun flowOf(
        trnType: TrnType,
        tradeAmount: String,
        cashAmount: String = "0"
    ) = PeriodicCashFlows()
        .apply {
            add(
                Trn(
                    trnType = trnType,
                    asset = asset,
                    quantity = BigDecimal.TEN,
                    tradeDate = recordDate,
                    tradeAmount = BigDecimal(tradeAmount),
                    tradeCurrency = Currency("USD"),
                    cashCurrency = Currency("SGD"),
                    cashAmount = BigDecimal(cashAmount)
                )
            )
        }.cashFlows
        .singleOrNull()
        ?.amount

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["BUY", "ADD", "EXPENSE", "COST_ADJUST", "DEDUCTION", "DEPOSIT"])
    fun `should take money paid into the holding as an outflow`(trnType: TrnType) {
        assertThat(flowOf(trnType, "10000")).isEqualTo(-10000.0)
    }

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["SELL", "REDUCE", "DIVI", "INCOME", "WITHDRAWAL"])
    fun `should take money the holding returned as an inflow, with or without a cash amount`(trnType: TrnType) {
        assertThat(flowOf(trnType, "10000")).isEqualTo(10000.0)
        assertThat(flowOf(trnType, "10000", "13500")).isEqualTo(10000.0)
    }

    @Test
    fun `should record a purchase settled in another currency at its trade currency amount`() {
        assertThat(flowOf(TrnType.BUY, "10000", "-13500")).isEqualTo(-10000.0)
    }

    @Test
    fun `should keep no trace of an entry reversed the same day, whichever comes first`() {
        val entry = add(null).copy(trnType = TrnType.EXPENSE, tradeAmount = BigDecimal("40"))
        val reversal = entry.copy(tradeAmount = BigDecimal("-40"))
        val dividend = entry.copy(trnType = TrnType.DIVI)

        listOf(listOf(entry, reversal), listOf(reversal, entry)).forEach { pair ->
            assertThat(PeriodicCashFlows().apply { pair.forEach { add(it) } }.cashFlows).isEmpty()
        }
        assertThat(PeriodicCashFlows().apply { listOf(entry, dividend).forEach { add(it) } }.cashFlows).hasSize(2)
        val later = reversal.copy(tradeDate = entry.tradeDate.plusDays(1))
        assertThat(PeriodicCashFlows().apply { listOf(entry, later).forEach { add(it) } }.cashFlows).hasSize(2)
    }

    @Test
    fun `should keep a reversed dividend as money paid back`() {
        assertThat(flowOf(TrnType.DIVI, "-25")).isEqualTo(-25.0)
    }

    @ParameterizedTest
    @EnumSource(TrnType::class, names = ["SPLIT", "BALANCE", "IGNORE"])
    fun `should record nothing for a trn that moves no money`(trnType: TrnType) {
        assertThat(flowOf(trnType, "10000")).isNull()
    }

    @Test
    fun `should convert a lone cash amount to trade currency, and record nothing without a rate`() {
        val cashOnly =
            add(null).copy(
                trnType = TrnType.BUY,
                tradeAmount = BigDecimal.ZERO,
                tradeCurrency = Currency("USD"),
                cashCurrency = Currency("SGD"),
                cashAmount = BigDecimal("-13400")
            )

        assertThat(PeriodicCashFlows().apply { add(cashOnly) }.cashFlows).isEmpty()
        assertThat(
            PeriodicCashFlows()
                .apply { add(cashOnly.copy(tradeCashRate = BigDecimal("1.34"))) }
                .cashFlows
                .single()
                .amount
        ).isEqualTo(-10000.0)
    }
}