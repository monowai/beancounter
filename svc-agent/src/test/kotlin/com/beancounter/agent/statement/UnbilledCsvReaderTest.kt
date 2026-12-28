package com.beancounter.agent.statement

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** A bank that says the card above the columns, and has a column each for debits and credits. */
private const val HEADED =
    """"Card Transaction Details For:","Sample Card 4111-2222-3333-1234",,,,
"Transactions as at:","28 Jan 2026",,,,
"",,,,,
"Credit Limit:","SGD 10000",,,,
"Transaction Date","Transaction Description","Transaction Type","Transaction Status","Debit Amount","Credit Amount"
"""
private const val HEADED_COLUMNS =
    """{"date":0,"description":1,"type":2,"status":3,"debit":4,"credit":5,
       "pendingValues":[],"paymentValues":["PAYMENT","LOYALTY & REWARDS"]}"""
private const val SIGNED_COLUMNS = """{"date":0,"description":1,"amount":2}"""

/** A card's transactions in the CSVs of different banks. No test here calls a model: each gives its answer. */
class UnbilledCsvReaderTest {
    private fun read(
        csv: String,
        columns: String
    ) = UnbilledCsvReader { _, _ -> columns }.read(checkNotNull(UnbilledCsv.of(csv.toByteArray())))

    private fun lines(
        csv: String,
        columns: String
    ) = read(csv, columns).cards.single().lines

    private fun row(
        description: String,
        debit: String = "",
        credit: String = "",
        type: String = "PURCHASE",
        status: String = "Settled",
        date: String = "02 Jan 2026"
    ) = """"$date","$description","$type","$status","$debit","$credit"""" + "\n"

    private fun headed(vararg rows: String) = lines(HEADED + rows.joinToString(""), HEADED_COLUMNS)

    private fun spend(lines: List<StatementLine>) =
        lines.map { (if (it.credit) "-" else "") + it.amount?.stripTrailingZeros()?.toPlainString() }

    @Test
    fun `should read the card, date and currency above the columns, but never the whole number`() {
        val proposal = read(HEADED + row("CORNER CAFE SINGAPORE SG", debit = "4.5"), HEADED_COLUMNS)

        assertThat(proposal.unbilled).isTrue()
        assertThat(proposal.issuer).isNull()
        assertThat(proposal.statementDate).isEqualTo(LocalDate.parse("2026-01-28"))
        assertThat(proposal.currency).isEqualTo("SGD")
        assertThat(proposal.cards.single().lastFour).isEqualTo("1234")
        assertThat(proposal.toString()).doesNotContain("4111", "2222")
    }

    @Test
    fun `should read a debit and a credit column, and leave out payments and what has not settled`() {
        val lines =
            headed(
                row("CORNER CAFE", debit = "1,204.5", credit = "0.00", date = "31 Dec 2025"),
                row("FEE REVERSAL", credit = "16.2", type = "REFUND & CREDITS"),
                row("AUTOPAY", credit = "752", type = "PAYMENT"),
                row("OFFSET WITH POINTS", credit = "32", type = "LOYALTY & REWARDS"),
                row("HOTEL HOLD", debit = "500", status = "Pending")
            )

        assertThat(lines.map { it.description }).containsExactly("CORNER CAFE", "FEE REVERSAL")
        assertThat(lines.first().date).isEqualTo(LocalDate.parse("2025-12-31"))
        assertThat(spend(lines)).containsExactly("1204.5", "-16.2")
    }

    @Test
    fun `should know a payment by its words when the model does not say which types are one`() {
        val csv =
            HEADED +
                row("CORNER CAFE", debit = "4.5") +
                row("OFFSET WITH POINTS", credit = "32", type = "OTHER") +
                row("STATEMENT CREDIT", credit = "20", type = "LOYALTY & REWARDS") +
                row("BILL", credit = "90", type = "PAYMENT") +
                row("CASHBACK", credit = "3.2", type = "CASH REBATES")

        val lines = lines(csv, """{"date":0,"description":1,"type":2,"status":3,"debit":4,"credit":5}""")

        assertThat(spend(lines)).containsExactly("4.5", "-3.2")
    }

    @Test
    fun `should not drop a charge for being of a type that pays the card`() {
        assertThat(spend(headed(row("BILL", debit = "9", type = "PAYMENT")))).containsExactly("9")
    }

    @Test
    fun `should name a merchant as the statement will and take the foreign amount off it`() {
        val lines =
            headed(
                row("FP*CORNER CAFE SINGAPORE SG", debit = "1"),
                row("POWER PTE LTD SINGAPORE SGP", debit = "1"),
                row("DAILY NEWS* 800-555-0100 NY USD 2.18", debit = "2.92")
            )

        assertThat(lines.map { it.description })
            .containsExactly("FP*CORNER CAFE", "POWER PTE LTD", "DAILY NEWS* XXXX0100 NY")
        assertThat(lines[0].merchantKey).isEqualTo("FP CORNER CAFE")
        assertThat(lines[2].foreignCurrency).isEqualTo("USD")
        assertThat(lines[2].foreignAmount).isEqualByComparingTo("2.18")
        assertThat(lines[2].amount).isEqualByComparingTo("2.92")
    }

    @Test
    fun `should read purchases printed positive or negative in one column`() {
        val positive = "Date,Description,Amount\n13/01/2026,CAFE,4.50\n14/01/2026,SHOP,8\n15/01/2026,SHOP REFUND,-3\n"
        val negative =
            "Date,Description,Amount\n01/13/2026,CAFE,-4.50\n01/14/2026,SHOP,-$8.00\n" +
                "01/15/2026,SHOP REFUND,$3\n"

        listOf(positive, negative).forEach { csv ->
            val lines = lines(csv, SIGNED_COLUMNS)
            assertThat(spend(lines)).containsExactly("4.5", "8", "-3")
            assertThat(lines.first().date).isEqualTo(LocalDate.parse("2026-01-13"))
        }
    }

    @Test
    fun `should read the date above the columns in the order of the rows' dates`() {
        val csv =
            "As at:,01/12/2026\nDate,Description,Amount\n" +
                "01/11/2026,CAFE,4.50\n01/10/2026,SHOP,8\n12/31/2025,BAR,3\n"

        assertThat(read(csv, SIGNED_COLUMNS).statementDate).isEqualTo(LocalDate.parse("2026-01-12"))
    }

    @Test
    fun `should not let payments decide which sign a purchase has`() {
        val csv =
            "Date,Description,Amount\n13/01/2026,CAFE,4.50\n14/01/2026,PAYMENT - THANK YOU,-90\n15/01/2026,AUTOPAY,-80\n"

        assertThat(spend(lines(csv, SIGNED_COLUMNS))).containsExactly("4.5")
    }

    @Test
    fun `should read a column that says which way each amount goes`() {
        val csv = "Date,Details,Amount,Dr/Cr\n13/01/2026,CAFE,4.50,D\n14/01/2026,SHOP REFUND,3.00,C\n"

        assertThat(spend(lines(csv, """{"date":0,"description":1,"amount":2,"direction":3,"creditValues":["C"]}""")))
            .containsExactly("4.5", "-3")
    }

    @Test
    fun `should read rows without column names`() {
        val proposal = read("2026-01-13,CAFE,4.50\n2026-01-14,SHOP,8.00\n", SIGNED_COLUMNS)

        assertThat(proposal.cards.single().lines).hasSize(2)
        assertThat(proposal.statementDate).isEqualTo(LocalDate.parse("2026-01-14"))
    }

    @Test
    fun `should leave the card and currency to the user when the file does not say them`() {
        val proposal = read("Date,Description,Amount\n13/01/2026,CAFE,4.50\n", SIGNED_COLUMNS)

        assertThat(proposal.currency).isNull()
        assertThat(proposal.cards.single().lastFour).isNull()
    }

    @Test
    fun `should tell cards and currency by their columns`() {
        val csv =
            "Date,Description,Amount,Currency,Card No.\n" +
                "13/01/2026,CAFE,4.50,NZD,XXXX-1111\n14/01/2026,SHOP,8,NZD,XXXX-2222\n15/01/2026,CAFE,5,NZD,XXXX-1111\n"
        val columns = """{"date":0,"description":1,"amount":2,"currency":3,"cardNumber":4}"""

        val proposal = read(csv, columns)

        assertThat(proposal.currency).isEqualTo("NZD")
        assertThat(proposal.cards.map { it.lastFour to it.lines.size }).containsExactly("1111" to 2, "2222" to 1)
        assertThatThrownBy { read(csv.replaceFirst("NZD", "USD"), columns) }
            .isInstanceOf(UnreadableStatementException::class.java)
    }

    @Test
    fun `should take the currency from the amount's name`() {
        assertThat(
            read("Date,Description,Amount (AUD)\n13/01/2026,CAFE,4.50\n", SIGNED_COLUMNS).currency
        ).isEqualTo("AUD")
    }

    @Test
    fun `should take a code alone above the columns for the currency only when it is named as one`() {
        val rows = "Date,Description,Amount\n13/01/2026,CAFE,4.50\n"

        assertThat(read("Currency:,SGD\n$rows", SIGNED_COLUMNS).currency).isEqualTo("SGD")
        assertThat(read("Transactions:,ALL\n$rows", SIGNED_COLUMNS).currency).isNull()
    }

    @Test
    fun `should read an amount with a space after its sign`() {
        val csv = "Date,Description,Amount\n13/01/2026,CAFE,4.50\n14/01/2026,SHOP,8\n15/01/2026,SHOP REFUND,- 3.00\n"

        assertThat(spend(lines(csv, SIGNED_COLUMNS))).containsExactly("4.5", "8", "-3")
    }

    @Test
    fun `should never read a decimal comma as thousands`() {
        val proposal =
            read("Date,Description,Amount\n13/01/2026,CAFE,8.00\n14/01/2026,SHOP,\"4,50\"\n", SIGNED_COLUMNS)

        assertThat(
            proposal.cards
                .single()
                .lines
                .map { it.amount?.toPlainString() }
        ).containsExactly("8.00", null)
    }

    @Test
    fun `should show the model no whole number, no holder and only some of many values`() {
        val rows = (1..20).joinToString("") { "13/01/2026,SHOP$it,$it.00,4111222233331234,JO EXAMPLE\n" }

        assertThat(shown("Date,Description,Amount,Card,Card Member\n$rows"))
            .contains("Card Member", "XXXX1234", "SHOP1", "SHOP5")
            .doesNotContain("4111", "JO EXAMPLE", "SHOP6")
    }

    @Test
    fun `should show the model no digit of an amount, only its sign, currency and length`() {
        val shown =
            shown(
                "Date,Description,Amount,Balance,Limit\n" +
                    "13/01/2026,CAFE USD 2.18,-4.50,\"1,234.56\",SGD 8765\n14/01/2026,SHOP,- 71,\"82,35\",\"6.543,21\"\n"
            )

        assertThat(shown)
            .contains("13/01/2026", "14/01/2026", "CAFE USD 9.99", "-9.99", "9,999.99", "SGD 9999", "99,99", "- 99")
            .doesNotContain("2.18", "4.50", "234", "8765", "71", "82", "543")
    }

    @Test
    fun `should hide an amount within words from the model, with a full stop before or after it`() {
        val shown = shown("Date,Description,Amount\n13/01/2026,CAFE NO.4.50,8\n14/01/2026,SHOP 6.70. UNIT 1234,8\n")

        assertThat(shown).contains("CAFE NO.9.99", "SHOP 9.99. UNIT 1234").doesNotContain("4.50", "6.70")
    }

    private fun shown(csv: String): String {
        val seen = mutableListOf<String>()
        UnbilledCsvReader { _, page ->
            seen += (page as StatementPage.Text).text
            SIGNED_COLUMNS
        }.read(checkNotNull(UnbilledCsv.of(csv.toByteArray())))
        return seen.single()
    }

    @Test
    fun `should show the model no holder, however the column is named or if it is not`() {
        val rows = "13/01/2026,CAFE,4.50,JO EXAMPLE\n14/01/2026,SHOP,8.00,JO EXAMPLE\n"

        listOf(
            "CardholderName",
            "card_member",
            "Name",
            "Name on Card",
            "Customer-Name",
            "EMail",
            "Account Owner",
            "UserName",
            "Nickname",
            "Transaction User"
        ).forEach {
            assertThat(shown("Date,Description,Amount,$it\n$rows")).describedAs(it).doesNotContain("JO EXAMPLE")
        }
        assertThat(shown(rows)).contains("CAFE").doesNotContain("JO EXAMPLE")
        assertThat(shown("Date,Description,Amount,Merchant Name\n$rows")).contains("JO EXAMPLE")
    }

    @Test
    fun `should show the model no words of an unnamed column unless they can only be the transactions`() {
        val holders =
            "13/01/2026,CAFE,4.50,JO EXAMPLE\n14/01/2026,SHOP,8.00,AL EXAMPLE\n" +
                "15/01/2026,BOOKS,9.00,JO EXAMPLE\n"

        assertThat(shown(holders)).contains("CAFE", "BOOKS").doesNotContain("EXAMPLE")
        assertThat(shown("13/01/2026,CAFE,4.50,JO EXAMPLE\n")).doesNotContain("EXAMPLE")
        assertThat(shown("13/01/2026,CAFE,4.50,D\n")).contains("CAFE", "\"D\"")
    }

    @Test
    fun `should show the model no words of a column left without a name beside named ones`() {
        val rows = "13/01/2026,CAFE,4.50,JO EXAMPLE\n14/01/2026,CAFE,8.00,AL EXAMPLE\n"

        listOf("Date,Description,Amount,", "Date,Description,Amount").forEach {
            assertThat(shown("$it\n$rows")).contains("CAFE").doesNotContain("EXAMPLE")
        }
        assertThat(shown("13/01/2026,KFC,4.50,JO EXAMPLE\n14/01/2026,BP,8.00,\n15/01/2026,BP,8.00,JO EXAMPLE\n"))
            .doesNotContain("EXAMPLE")
        assertThat(shown("13/01/2026,KFC,4.50,JO EXAMPLE\n14/01/2026,BP,8.00,JO EXAMPLE\n"))
            .doesNotContain("EXAMPLE")
    }

    @Test
    fun `should not take words that only contain a column's name for one`() {
        listOf("JO CANDIDATE,UPDATED BY AL,SAMPLE\n", "Dr Jo Candidate,10 Sample Dr,Sample Card\n").forEach {
            assertThat(shown(it + "13/01/2026,CAFE,4.50\n")).doesNotContainIgnoringCase("CANDIDATE", "SAMPLE")
        }
    }

    @Test
    fun `should not take the holder's own line for the columns' names`() {
        assertThat(
            shown("JO EXAMPLE,10 SAMPLE ROAD,Sample Card\n13/01/2026,CAFE,4.50\n")
        ).doesNotContain("EXAMPLE", "ROAD")
    }

    @Test
    fun `should not take a line about the card for the columns' names`() {
        listOf(
            "Card type JO EXAMPLE,Reference 4111-2222-3333-1234,Status\n",
            "Card type JO EXAMPLE,Credit limit,SGD 10000\n",
            "Card type JO EXAMPLE,Statement date,12/01/2026\n"
        ).forEach {
            assertThat(shown(it + "13/01/2026,CAFE,4.50\n")).describedAs(it).doesNotContain("EXAMPLE", "1234")
        }
    }

    @Test
    fun `should refuse a file far larger than a card's transactions`() {
        val row = "13/01/2026,CAFE,4.50"

        listOf(row + ",x".repeat(60), "$row\n".repeat(5_001), "$row,${"1".repeat(501)}").forEach {
            assertThatThrownBy { UnbilledCsv.of(it.toByteArray()) }
                .isInstanceOf(UnreadableStatementException::class.java)
                .hasMessageContaining("too large")
        }
    }

    @Test
    fun `should refuse an answer that does not say where the date, description and amount are`() {
        val csv = "Date,Description,Amount\n13/01/2026,CAFE,4.50\n"

        listOf(
            """{"description":1,"amount":2}""",
            """{"date":0,"amount":2}""",
            """{"date":0,"description":1}""",
            """{"date":0,"description":1,"amount":9}"""
        ).forEach {
            assertThatThrownBy { read(csv, it) }
                .describedAs(it)
                .isInstanceOf(UnreadableStatementException::class.java)
                .hasMessageContaining("columns of the file")
        }
        assertThatThrownBy { read(csv, "no idea") }.isInstanceOf(UnreadableStatementException::class.java)
        assertThatThrownBy { headed(row("AUTOPAY", credit = "752", type = "PAYMENT")) }
            .isInstanceOf(UnreadableStatementException::class.java)
    }

    @Test
    fun `should not take a file without transactions for one`() {
        listOf("PK\u0003\u0004", "Name,Town,Age\nJo,Here,5\n", "Notes\n\"left open", HEADED + "\"left open").forEach {
            assertThat(UnbilledCsv.of(it.toByteArray())).isNull()
        }
    }
}