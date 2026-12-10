package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What of a statement page's text a model may see. Every name, address and number here is made up. */
class StatementScrubberTest {
    @Test
    fun `should mask a card number to its last four digits however it is printed`() {
        assertThat(StatementScrubber.scrub("VISA PLATINUM 4111 2222 3333 4444"))
            .isEqualTo("VISA PLATINUM XXXX4444")
        assertThat(StatementScrubber.scrub("CARD NO 4111-2222-3333-4444")).isEqualTo("CARD NO XXXX4444")
        assertThat(StatementScrubber.scrub("AMEX 3782 822463 10005 TOTAL 1.00")).contains("XXXX0005")
        assertThat(StatementScrubber.scrub("CARD 4111222233334444 TOTAL 1.00")).contains("XXXX4444")
        assertThat(StatementScrubber.scrub("CARD XXXX XXXX XXXX 4444 TOTAL 1.00")).contains("XXXX4444")
    }

    @Test
    fun `should mask an account number`() {
        assertThat(StatementScrubber.scrub("PAY FROM 012-345678-9 TOTAL 1.00"))
            .isEqualTo("PAY FROM XXXX6789 TOTAL 1.00")
    }

    @Test
    fun `should leave dates, amounts and short numbers as printed`() {
        val line = "15-10-2026 16-10-2026 SHOP 1234 1,234.56"

        assertThat(StatementScrubber.scrub(line)).isEqualTo(line)
        assertThat(StatementScrubber.scrub("02 JAN GRAB 123 456789 12.50")).isEqualTo("02 JAN GRAB XXXX6789 12.50")
    }

    @Test
    fun `should drop the card holder's name and address`() {
        val page =
            """
            MR JOHN EXAMPLE
            123 SAMPLE STREET #05-67
            SAMPLE TOWERS
            SINGAPORE 238888
            jane@example.com
            CREDIT CARDS STATEMENT OF ACCOUNT
            STATEMENT DATE 15 OCT 2026  PAYMENT DUE DATE 05 NOV 2026
            VISA PLATINUM 4111 2222 3333 4444
            02 OCT CORNER CAFE 12.50
            SUB-TOTAL 12.50
            """.trimIndent()

        assertThat(StatementScrubber.scrub(page))
            .isEqualTo(
                """
                CREDIT CARDS STATEMENT OF ACCOUNT
                STATEMENT DATE 15 OCT 2026  PAYMENT DUE DATE 05 NOV 2026
                VISA PLATINUM XXXX4444
                02 OCT CORNER CAFE 12.50
                SUB-TOTAL 12.50
                """.trimIndent()
            )
    }

    @Test
    fun `should take a name or email off a line that is kept`() {
        assertThat(StatementScrubber.scrub("MR JOHN EXAMPLE STATEMENT DATE 15 OCT 2026"))
            .isEqualTo("STATEMENT DATE 15 OCT 2026")
        assertThat(StatementScrubber.scrub("MS JANE EXAMPLE 4111 2222 3333 4444")).isEqualTo("XXXX4444")
        assertThat(StatementScrubber.scrub("STATEMENT FOR jane@example.com")).isEqualTo("STATEMENT FOR")
    }

    @Test
    fun `should keep a transaction's description whole`() {
        val line = "02 OCT DR SMITH CLINIC 120.00"

        assertThat(StatementScrubber.scrub(line)).isEqualTo(line)
    }

    @Test
    fun `should keep date headings, totals and the issuer`() {
        assertThat(StatementScrubber.scrub("EXAMPLE BANK\n15 OCTOBER\nTOTAL DUE 99.00\nREWARDS EARNED"))
            .isEqualTo("EXAMPLE BANK\n15 OCTOBER\nTOTAL DUE 99.00")
    }
}