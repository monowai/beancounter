package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

private const val HEAD =
    """"Card Transaction Details For:","Sample Card 4111-2222-3333-1234",,,,,,
"Transactions as at:","28 Jan 2026",,,,,,
"",,,,,,,
"Credit Limit:","SGD 10000",,,,,,
"Available Limit:","SGD 9000.5",,,,,,
"",,,,,,,
"""
private const val COLUMNS =
    """"Transaction Date","Transaction Posting Date","Transaction Description","Transaction Type",""" +
        """"Payment Type","Transaction Status","Debit Amount","Credit Amount"
"""

/** The transactions a bank lets a card holder download before their statement is made. */
class UnbilledCsvTest {
    private fun row(
        description: String,
        debit: String = "",
        credit: String = "",
        type: String = "PURCHASE",
        status: String = "Settled",
        date: String = "02 Jan 2026"
    ) = """"$date","03 Jan 2026","$description","$type","Contactless","$status","$debit","$credit"""" + "\n"

    private fun read(vararg rows: String) =
        checkNotNull(UnbilledCsv.read((HEAD + COLUMNS + rows.joinToString("")).toByteArray()))

    private fun lines(vararg rows: String) = read(*rows).cards.single().lines

    @Test
    fun `should read the card, the date it runs to and its currency, but never the whole number`() {
        val proposal = read(row("CORNER CAFE SINGAPORE SG", debit = "4.5"))

        assertThat(proposal.unbilled).isTrue()
        assertThat(proposal.statementDate).isEqualTo(LocalDate.parse("2026-01-28"))
        assertThat(proposal.currency).isEqualTo("SGD")
        assertThat(proposal.cards.single().lastFour).isEqualTo("1234")
        assertThat(proposal.cards.single().difference).isNull()
        assertThat(proposal.toString()).doesNotContain("4111", "2222")
    }

    @Test
    fun `should read a purchase in the month it was made and a refund as a credit`() {
        val lines =
            lines(
                row("CORNER CAFE SINGAPORE SG", debit = "1,204.5", date = "31 Dec 2025"),
                row("FEE REVERSAL", credit = "16.2", type = "REFUND & CREDITS")
            )

        assertThat(lines.map { it.date })
            .containsExactly(LocalDate.parse("2025-12-31"), LocalDate.parse("2026-01-02"))
        assertThat(lines.map { it.credit }).containsExactly(false, true)
        assertThat(lines[0].amount).isEqualByComparingTo("1204.5")
        assertThat(lines[1].amount).isEqualByComparingTo("16.2")
    }

    @Test
    fun `should name a merchant as the statement will, so past choices for it hold`() {
        val lines =
            lines(
                row("FP*CORNER CAFE SINGAPORE SG", debit = "1"),
                row("STREAMING HELP.EXAMPLE.COM SG SG", debit = "1"),
                row("POWER PTE LTD SINGAPORE SGP", debit = "1"),
                row("MUSIC APP STOCKHOLM SE", debit = "1")
            )

        assertThat(lines.map { it.description }).containsExactly(
            "FP*CORNER CAFE",
            "STREAMING HELP.EXAMPLE.COM",
            "POWER PTE LTD",
            "MUSIC APP STOCKHOLM SE"
        )
        assertThat(lines[0].merchantKey).isEqualTo("FP CORNER CAFE")
    }

    @Test
    fun `should take the foreign amount off the merchant's name`() {
        val line = lines(row("DAILY NEWS* 800-555-0100 NY USD 2.18", debit = "2.92")).single()

        assertThat(line.description).isEqualTo("DAILY NEWS* XXXX0100 NY")
        assertThat(line.foreignCurrency).isEqualTo("USD")
        assertThat(line.foreignAmount).isEqualByComparingTo(BigDecimal("2.18"))
        assertThat(line.amount).isEqualByComparingTo("2.92")
    }

    @Test
    fun `should leave out payments to the card and what has not settled`() {
        val lines =
            lines(
                row("AUTOPAY", credit = "752", type = "PAYMENT"),
                row("OFFSET WITH POINTS", credit = "32", type = "LOYALTY & REWARDS"),
                row("HOTEL HOLD", debit = "500", status = "Pending"),
                row("CASHBACK", credit = "3.2", type = "CASH REBATES")
            )

        assertThat(lines.map { it.description }).containsExactly("CASHBACK")
    }

    @Test
    fun `should not take another CSV or other text for one`() {
        assertThat(UnbilledCsv.read("Date,Amount\n2026-01-01,5\n".toByteArray())).isNull()
        assertThat(UnbilledCsv.read("PK\u0003\u0004".toByteArray())).isNull()
    }

    @Test
    fun `should take text with a quote left open for no CSV at all`() {
        assertThat(UnbilledCsv.read("Notes\n\"left open".toByteArray())).isNull()
        assertThat(UnbilledCsv.read((HEAD + COLUMNS + "\"left open").toByteArray())).isNull()
    }

    @Test
    fun `should refuse one with no purchases, or that does not say its date or currency`() {
        assertThatThrownBy { read(row("AUTOPAY", credit = "752", type = "PAYMENT")) }
            .isInstanceOf(UnreadableStatementException::class.java)
        listOf("Transactions as at:", "Credit Limit:").forEach { missing ->
            val head = HEAD.lines().filterNot { missing in it }.joinToString("\n")
            assertThatThrownBy { UnbilledCsv.read((head + COLUMNS + row("CAFE", debit = "1")).toByteArray()) }
                .isInstanceOf(UnreadableStatementException::class.java)
        }
    }
}