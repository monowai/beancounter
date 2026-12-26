package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Which printed lines can only be a transaction. */
class TransactionRowTest {
    @Test
    fun `should know a page that prints a transaction`() {
        val rows =
            listOf(
                "02 OCT CORNER CAFE 18.40",
                "02 OCT CORNER CAFE 18.40 1,131.60",
                "02/10 GIRO 18.40 131.60DR",
                "2026-10-02 PAY 5,000.00 CR",
                "15-OCT-2026 INTEREST 0.12",
                "SAVINGS\n02 OCT BALANCE B/F 150.00\n03 OCT RENT 100.00 50.00"
            )

        assertThat(rows).allMatch(TransactionRow::isIn)
    }

    @Test
    fun `should not take a summary, a balance, a rate or terms for a transaction`() {
        val others =
            listOf(
                "15 OCT 2026 1,234.50 50.00",
                "15-OCT-2026 SGD 1,234.50",
                "15 OCT 2026 S${"$"}1,234.50 CR",
                "30 NOV 2026 XXXX6789 1,234.00",
                "02 OCT BALANCE B/F 150.00",
                "30 NOV CLOSING BALANCE 150.00",
                "05 NOV 2026 MINIMUM PAYMENT DUE 50.00",
                "01 JAN 2027 SAVINGS RATE 0.05%",
                "01 JAN 2027 A LATE FEE OF 100.00 APPLIES",
                "CORNER CAFE 18.40"
            )

        assertThat(others).noneMatch(TransactionRow::isIn)
    }
}