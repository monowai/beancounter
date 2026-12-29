package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What of a statement page's text a model may see. Every name, address and number here is made up. */
class StatementScrubberTest {
    @Test
    fun `should mask a card number to its last four digits however it is printed`() {
        assertThat(StatementScrubber.scrub("VISA PLATINUM 4111 2222 3333 4444")).isEqualTo("XXXX4444")
        assertThat(StatementScrubber.scrub("CARD NO 4111-2222-3333-4444")).isEqualTo("XXXX4444")
        assertThat(StatementScrubber.scrub("AMEX 3782 822463 10005 TOTAL 1.00")).contains("XXXX0005")
        assertThat(StatementScrubber.scrub("CARD 4111222233334444 TOTAL 1.00")).contains("XXXX4444")
        assertThat(StatementScrubber.scrub("CARD XXXX XXXX XXXX 4444 TOTAL 1.00")).contains("XXXX4444")
    }

    @Test
    fun `should mask an account number`() {
        assertThat(StatementScrubber.scrub("PAY FROM 012-345678-9 TOTAL 1.00"))
            .isEqualTo("XXXX6789 TOTAL 1.00")
    }

    @Test
    fun `should mask an account number that starts with a two digit bank`() {
        assertThat(StatementScrubber.numbersMasked("Account 00-0000-0123456-78")).isEqualTo("Account XXXX5678")
        assertThat(StatementScrubber.numbersMasked("Account 00-0000-0123456-078.")).isEqualTo("Account XXXX6078.")
        assertThat(StatementScrubber.numbersMasked("ACCOUNT NO00-0000-0123456-78")).isEqualTo("ACCOUNT NO XXXX5678")
    }

    @Test
    fun `should drop a name before a number that is printed against a word`() {
        assertThat(StatementScrubber.scrub("JOHN EXAMPLE ACCOUNT NO00-0000-0123456-78")).isEqualTo("XXXX5678")
    }

    @Test
    fun `should find the numbers printed whole, and none that is masked, short or an amount`() {
        val text = "Account 012-345678-9 2026\n00-0000-0123456-78\nCard XXXX XXXX 1234 5678\n15 OCT 2026 1,234,567.89"

        assertThat(AccountNumbers.whole(text)).containsExactly("012-345678-9", "00-0000-0123456-78")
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
                XXXX4444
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

    @Test
    fun `should keep a currency printed only as a column heading`() {
        val page = "JOHN EXAMPLE\nDate Description Withdrawals\nSGD\nDeposits\nSGD\nALL SAINTS\nBalance (SGD)"

        assertThat(StatementScrubber.scrub(page, StatementKind.BANK)).isEqualTo("SGD\nSGD\nBalance (SGD)")
        assertThat(StatementScrubber.scrub("Date Date SGD SGD SGD")).isEqualTo("Date Date SGD SGD SGD")
    }

    @Test
    fun `should keep an amount printed with CR against it`() {
        val page = "PREVIOUS BALANCE 50.00CR\n02 OCT DR SMITH CLINIC 12.50CR\nCASHBACK 4.10cr"

        assertThat(StatementScrubber.scrub(page)).isEqualTo(page)
    }

    @Test
    fun `should drop a name printed without a title beside a card number`() {
        assertThat(StatementScrubber.scrub("JOHN EXAMPLE 4111 2222 3333 4444")).isEqualTo("XXXX4444")
        assertThat(StatementScrubber.scrub("JANE O'EXAMPLE-SMITH XXXX XXXX XXXX 5555 SUB-TOTAL 40.00"))
            .isEqualTo("XXXX5555 SUB-TOTAL 40.00")
        assertThat(StatementScrubber.scrub("STATEMENT DATE 15 OCT JOHN EXAMPLE 4111 2222 3333 4444"))
            .isEqualTo("STATEMENT DATE 15 OCT XXXX4444")
    }

    @Test
    fun `should keep a transaction that names a card number whole`() {
        val line = "02 OCT PAYMENT FROM CARD 4111 2222 3333 4444 12.50"

        assertThat(StatementScrubber.scrub(line)).isEqualTo("02 OCT PAYMENT FROM CARD XXXX4444 12.50")
    }

    @Test
    fun `should not send an address line for a number that reads like a date`() {
        val page = "MR JOHN EXAMPLE\n10/12 SAMPLE ROAD\nSAMPLEVILLE 3/4\n15/10\nMON 16/10\n16/10 CORNER CAFE 12.50"

        assertThat(StatementScrubber.scrub(page)).isEqualTo("15/10\nMON 16/10\n16/10 CORNER CAFE 12.50")
    }

    @Test
    fun `should take out an identity card number, whole or masked`() {
        assertThat(StatementScrubber.scrub("NRIC S1234567D STATEMENT DATE 15 OCT 2026"))
            .isEqualTo("NRIC  STATEMENT DATE 15 OCT 2026")
        assertThat(StatementScrubber.scrub("ID: T****567J TOTAL DUE 99.00")).isEqualTo("ID:  TOTAL DUE 99.00")
        assertThat(StatementScrubber.numbersMasked("FIN G7654321N")).isEqualTo("FIN ")
    }

    @Test
    fun `should keep the lines a bank prints under a transaction, but never a name and address block`() {
        val page =
            """
            MR JOHN EXAMPLE
            123 SAMPLE STREET #05-67
            BALANCE BROUGHT FORWARD 100.00
            SAMPLE TOWERS
            02 OCT INWARD GIRO 5,000.00 5,100.00
            SALARY
            EXAMPLE PTE LTD 4111 2222 3333 4444
            03 OCT DEBIT CARD 12.50 5,087.50
            CORNER CAFE
            REF LINE
            THIRD LINE
            SAMPLE FOOTER
            """.trimIndent()

        assertThat(StatementScrubber.scrub(page, StatementKind.BANK))
            .isEqualTo(
                """
                BALANCE BROUGHT FORWARD 100.00
                02 OCT INWARD GIRO 5,000.00 5,100.00
                SALARY
                EXAMPLE PTE LTD XXXX4444
                03 OCT DEBIT CARD 12.50 5,087.50
                CORNER CAFE
                REF LINE
                THIRD LINE
                """.trimIndent()
            )
    }

    @Test
    fun `should take a name off a heading printed under a bank transaction`() {
        assertThat(
            StatementScrubber.scrub("02 OCT FEE 1.00\nMR JOHN EXAMPLE STATEMENT DATE 15 OCT 2026", StatementKind.BANK)
        ).isEqualTo("02 OCT FEE 1.00\nSTATEMENT DATE 15 OCT 2026")
    }

    @Test
    fun `should drop a name and address printed after the last bank transaction or its balance`() {
        val address = "JOHN EXAMPLE\n123 SAMPLE STREET\n#05-67 SAMPLE TOWERS\nSINGAPORE 238888"

        listOf(
            "BALANCE CARRIED FORWARD 7,761.92",
            "30 NOV BALANCE CARRIED FORWARD 7,761.92",
            "30 NOV CLOSING BALANCE 7,761.92",
            "30 NOV BALANCE C/F 7,761.92"
        ).forEach { balance ->
            assertThat(StatementScrubber.scrub("02 NOV FEE 1.00\n$balance\n$address", StatementKind.BANK))
                .isEqualTo("02 NOV FEE 1.00\n$balance")
        }
        listOf("123 SAMPLE STREET", "#05-67 SAMPLE TOWERS", "SINGAPORE 238888").forEach { line ->
            assertThat(
                StatementScrubber.scrub("02 NOV FEE 1.00\n$line\nJOHN EXAMPLE", StatementKind.BANK)
            ).isEqualTo("02 NOV FEE 1.00")
        }
    }

    @Test
    fun `should take a titled name off a line under a bank transaction`() {
        assertThat(
            StatementScrubber.scrub(
                "02 NOV FAST TRANSFER 1.00\nRENT MR JOHN EXAMPLE\nMDM JANE EXAMPLE",
                StatementKind.BANK
            )
        ).isEqualTo("02 NOV FAST TRANSFER 1.00\nRENT")
    }

    @Test
    fun `should keep an overdrawn amount printed with its mark against it`() {
        val page = "BALANCE B/F 50.00DR\n02 OCT OVERDRAFT INTEREST 1.25DR\nBALANCE C/F 51.25OD"

        assertThat(StatementScrubber.scrub(page, StatementKind.BANK)).isEqualTo(page)
    }

    @Test
    fun `should take an address off a line it shares with what is needed`() {
        for (kind in StatementKind.entries) {
            assertThat(StatementScrubber.scrub("#09-123 1800 555 0000 (Within Singapore)", kind))
                .isEqualTo("XXXX0000 (Within Singapore)")
            assertThat(StatementScrubber.scrub("BLK 12 EXAMPLE STREET 4 STATEMENT DATE 15 OCT 2026", kind))
                .isEqualTo("STATEMENT DATE 15 OCT 2026")
            assertThat(StatementScrubber.scrub("SINGAPORE 123456 TOTAL DUE 99.00", kind)).isEqualTo("TOTAL DUE 99.00")
            assertThat(StatementScrubber.scrub("30 NOV STATEMENT CLOSE DATE", kind))
                .isEqualTo("30 NOV STATEMENT CLOSE DATE")
        }
    }

    @Test
    fun `should take policy numbers and payment references off a bank transaction`() {
        val page =
            """
            02 NOV GIRO 13.27 1,000.00
            COLL P123456789
            EXAMPLE INSURER
            P123456789
            03 NOV GIRO 20.00 980.00
            INSU 12345678
            OTHER INSURER XYZ0123456
            Ref12345678
            04 NOV BILL PAYMENT 80.00 900.00
            EXAMPLE CARDS
            4111-2222-3333-4444
            """.trimIndent()

        assertThat(StatementScrubber.scrub(page, StatementKind.BANK)).isEqualTo(
            """
            02 NOV GIRO 13.27 1,000.00
            COLL
            EXAMPLE INSURER
            03 NOV GIRO 20.00 980.00
            INSU
            OTHER INSURER
            04 NOV BILL PAYMENT 80.00 900.00
            EXAMPLE CARDS
            XXXX4444
            """.trimIndent()
        )
    }

    @Test
    fun `should take a street numbered with a slash off a line under a bank transaction`() {
        val page = "02 NOV FEE 1.00\nCORNER CAFE\n10/12 SAMPLE ROAD\n12A/34 SAMPLE STREET 5"

        assertThat(StatementScrubber.scrub(page, StatementKind.BANK)).isEqualTo("02 NOV FEE 1.00\nCORNER CAFE")
    }
}