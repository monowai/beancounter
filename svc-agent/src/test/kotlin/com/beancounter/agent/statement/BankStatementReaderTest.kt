package com.beancounter.agent.statement

import com.beancounter.common.utils.BcJson
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** What the reader makes of the model's reply to a bank account statement. No test here calls a model. */
class BankStatementReaderTest {
    private val text = StatementDocument(listOf(StatementPage.Text("statement text")))

    private fun read(reply: String) = BankStatementReader { _, _ -> reply }.read(text)

    private fun account(
        vararg lines: String,
        balances: String = """"openingBalance":"1,000.00","closingBalance":"5,900.00","""
    ) = """{"account":"bank","issuer":"Example Bank","statementDate":"2027-01-31","currency":"sgd","accounts":[
           {"accountNumber":"012-345678-9",$balances"lines":[${lines.joinToString(",")}]}]}"""

    private val salary = """{"date":"25 JAN","description":"SALARY EXAMPLE","amount":"5,000.00","credit":true}"""
    private val rent = """{"date":"28 DEC","description":"RENT","amount":"100.00"}"""

    @Test
    fun `should read an account's lines, dates and masked number`() {
        val proposal = read(account(rent, salary))

        val account = proposal.accounts.single()
        assertThat(proposal.issuer).isEqualTo("Example Bank")
        assertThat(account.currency).isEqualTo("SGD")
        assertThat(account.lastFour).isEqualTo("6789")
        assertThat(account.lines.map { it.date })
            .containsExactly(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 25))
        assertThat(account.lines.map { it.credit }).containsExactly(false, true)
        assertThat(account.lines.last().amount).isEqualByComparingTo("5000.00")
    }

    private fun numberOf(
        printed: String,
        vararg numbers: String
    ): String? {
        val document = StatementDocument(text.pages, printedNumbers = numbers.toList())
        val reply = account(rent).replace("012-345678-9", printed)
        return BankStatementReader { _, _ -> reply }
            .read(document)
            .accounts
            .single()
            .accountNumber
    }

    @Test
    fun `should give an account the printed number that ends as its masked one does`() {
        assertThat(numberOf("XXXX6789", "4000 1111 2222 3333", "012-345678-9", "012-345678-9"))
            .isEqualTo("012-345678-9")
    }

    @Test
    fun `should not take a whole number the text does not print`() {
        assertThat(numberOf("999-945678-0", "012-345678-9")).isNull()
        assertThat(numberOf("999-945678-0")).isNull()
        assertThat(numberOf("999-996678-9", "012-345678-9")).isEqualTo("012-345678-9")
    }

    @Test
    fun `should take a whole number as given when there is no text to check it against`() {
        assertThat(AccountNumbers.wholeOf("012-345678-9", printed = null)).isEqualTo("012-345678-9")
        assertThat(AccountNumbers.wholeOf("XXXX6789", printed = null)).isNull()
    }

    @Test
    fun `should give no number when two end the same, or none does`() {
        assertThat(numberOf("XXXX6789", "012-345678-9", "999-945678-9")).isNull()
        assertThat(numberOf("XXXX6789", "4000 1111 2222 3333")).isNull()
        assertThat(numberOf("6789")).isNull()
    }

    @Test
    fun `should give a number the model was shown whole`() {
        assertThat(numberOf("12345678")).isEqualTo("12345678")
    }

    @Test
    fun `should find no difference when the opening balance and every line come to the closing balance`() {
        val account = read(account(rent, salary)).accounts.single()

        assertThat(account.read).isEqualByComparingTo("5900.00")
        assertThat(account.difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should say how far the lines are from the closing balance when one was missed`() {
        val proposal = read(account(rent))

        assertThat(proposal.accounts.single().difference).isEqualByComparingTo("-5000.00")
        assertThat(BcJson.objectMapper.writeValueAsString(proposal)).contains(""""difference":-5000.00""")
    }

    @Test
    fun `should not check an account that prints no opening balance`() {
        val account =
            read(
                account("""{"date":"25 JAN","description":"PAY","amount":"5.00","balance":"9.00"}""", balances = "")
            ).accounts.single()

        assertThat(account.read).isNull()
        assertThat(account.difference).isNull()
    }

    @Test
    fun `should tell money in from money out by the balance printed after a line, not by the model's flag`() {
        val account =
            read(
                account(
                    """{"date":"02 JAN","description":"A","amount":"100.00","credit":true,"balance":"900.00"}""",
                    """{"date":"03 JAN","description":"B","amount":"5,000.00","balance":"5,900.00"}"""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.credit }).containsExactly(false, true)
        assertThat(account.difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should follow a balance printed only after the last of several lines`() {
        val account =
            read(
                account(
                    """{"date":"02 JAN","description":"A","amount":"100.00"}""",
                    """{"date":"02 JAN","description":"B","amount":"5,000.00","balance":"5,900.00"}"""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.credit }).containsExactly(false, true)
    }

    @Test
    fun `should follow the balances of a statement listed newest first, keeping its order`() {
        val account =
            read(
                account(
                    """{"date":"03 JAN","description":"B","amount":"5,000.00","balance":"5,900.00"}""",
                    """{"date":"02 JAN","description":"A","amount":"100.00","credit":true,"balance":"900.00"}""",
                    balances = """"openingBalance":"1,000.00","""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.description }).containsExactly("B", "A")
        assertThat(account.lines.map { it.credit }).containsExactly(true, false)
    }

    @Test
    fun `should read an overdrawn balance as negative`() {
        val account =
            read(
                account(rent, balances = """"openingBalance":"50.00","closingBalance":"50.00 DR",""")
            ).accounts.single()

        assertThat(account.closingBalance).isEqualByComparingTo("-50.00")
        assertThat(account.difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should read figure dates day first, or month first when a date can only be that`() {
        fun dates(vararg printed: String) =
            read(
                account(*printed.map { """{"date":"$it","description":"A","amount":"1.00"}""" }.toTypedArray())
            ).accounts.single().lines.map { it.date }

        assertThat(dates("03/01/2027", "25/01/2027"))
            .containsExactly(LocalDate.of(2027, 1, 3), LocalDate.of(2027, 1, 25))
        assertThat(dates("01/03/2027", "01/25/2027"))
            .containsExactly(LocalDate.of(2027, 1, 3), LocalDate.of(2027, 1, 25))
        assertThat(dates("25/01")).containsExactly(LocalDate.of(2027, 1, 25))
    }

    @Test
    fun `should join an account that runs onto the next page and keep another apart`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) {
                    account(rent, balances = """"openingBalance":"1,000.00",""")
                } else {
                    """{"accounts":[{"closingBalance":"5,900.00","lines":[$salary]},
                       {"accountNumber":"XXXX1111","currency":"USD","lines":[$salary]}]}"""
                }
            }

        val accounts = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).accounts

        assertThat(accounts.map { it.lastFour }).containsExactly("6789", "1111")
        assertThat(accounts.map { it.currency }).containsExactly("SGD", "USD")
        assertThat(accounts.first().difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should mask a long number in a description`() {
        val line =
            read(account("""{"date":"02 JAN","description":"BILL 4000 1234 5678 9012","amount":"1.00"}"""))
                .accounts
                .single()
                .lines
                .single()

        assertThat(line.description).isEqualTo("BILL XXXX9012")
        assertThat(line.merchantKey).isEqualTo("BILL")
    }

    @Test
    fun `should refuse a card statement, and one with no transactions`() {
        assertThatThrownBy { read("""{"account":"card","accounts":[]}""") }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("card statement")
        assertThatThrownBy { read(account()) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("No transactions")
        assertThatThrownBy { read("no idea") }.isInstanceOf(UnreadableStatementException::class.java)
    }

    @Test
    fun `should correct an earlier line when several share the balance printed after the last`() {
        val account =
            read(
                account(
                    """{"date":"02 JAN","description":"RENT","amount":"850.00","credit":true}""",
                    """{"date":"02 JAN","description":"CAFE","amount":"18.40","balance":"131.60"}"""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.credit }).containsExactly(false, false)
    }

    @Test
    fun `should keep the model's reading when more than one could come to the shared balance`() {
        val account =
            read(
                account(
                    """{"date":"02 JAN","description":"A","amount":"5.00"}""",
                    """{"date":"02 JAN","description":"B","amount":"5.00"}""",
                    """{"date":"02 JAN","description":"C","amount":"5.00","balance":"1,005.00"}"""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.credit }).containsExactly(false, false, false)
    }

    @Test
    fun `should not take a balance at the foot or head of a middle page as closing or opening`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) {
                    account(rent, balances = """"closingBalance":"900.00",""")
                } else {
                    """{"accounts":[{"openingBalance":"900.00","lines":[
                       {"date":"25 JAN","description":"PAY","amount":"5,000.00","balance":"5,900.00"}]}]}"""
                }
            }

        val account = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).accounts.single()

        assertThat(account.openingBalance).isNull()
        assertThat(account.closingBalance).isNull()
    }

    private val closed = """"openingBalance":"1,000.00","closingBalance":"900.00","lines":[$rent]"""
    private val other =
        """{"accountNumber":"XXXX1111","openingBalance":"0.00","closingBalance":"5,000.00","lines":[$salary]}"""

    @Test
    fun `should not check an account when the next page starts with another, as the rest of it can be missing`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) {
                    """{"accounts":[{"accountNumber":"XXXX6789",$closed}]}"""
                } else {
                    """{"accounts":[$other]}"""
                }
            }

        val accounts = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).accounts

        assertThat(accounts.first().closingBalance).isNull()
        assertThat(accounts.first().difference).isNull()
        assertThat(accounts.last().difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should check an account that ends on the page where another starts`() {
        val accounts = read("""{"accounts":[{"accountNumber":"XXXX6789",$closed},$other]}""").accounts

        assertThat(accounts).hasSize(2).allSatisfy { assertThat(it.difference).isEqualByComparingTo("0") }
    }

    @Test
    fun `should not join pages in different currencies, however the currency is given`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) account(rent) else """{"currency":"USD","accounts":[{"lines":[$salary]}]}"""
            }

        val accounts = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).accounts

        assertThat(accounts.map { it.currency }).containsExactly("SGD", "USD")
        assertThat(accounts.map { it.lines.size }).containsExactly(1, 1)
    }

    @Test
    fun `should refuse a card statement that only a later page shows to be one`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) """{"accounts":[{"lines":[$rent]}]}""" else """{"account":"card","accounts":[]}"""
            }

        assertThatThrownBy { reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("card statement")
    }

    @Test
    fun `should keep two accounts on a page apart when neither prints its number`() {
        val accounts =
            read("""{"account":"bank","currency":"SGD","accounts":[{"lines":[$rent]},{"lines":[$salary]}]}""").accounts

        assertThat(accounts.map { account -> account.lines.map { it.description } })
            .containsExactly(listOf("RENT"), listOf("SALARY EXAMPLE"))
    }

    @Test
    fun `should correct a line that shares its balance with one whose amount was not read`() {
        val account =
            read(
                account(
                    """{"date":"02 JAN","description":"NOTE","credit":true}""",
                    """{"date":"02 JAN","description":"RENT","amount":"100.00","credit":true,"balance":"900.00"}"""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.credit }).containsExactly(true, false)
    }

    @Test
    fun `should not let one misread date turn the others month first`() {
        val account =
            read(
                account(
                    *listOf("03/01/2027", "25/01/2027", "01/28/2027")
                        .map { """{"date":"$it","description":"A","amount":"1.00"}""" }
                        .toTypedArray()
                )
            ).accounts.single()

        assertThat(account.lines.map { it.date })
            .containsExactly(LocalDate.of(2027, 1, 3), LocalDate.of(2027, 1, 25), null)
    }

    @Test
    fun `should correct a line that shares its balance with others that moved nothing`() {
        val account =
            read(
                account(
                    """{"date":"02 JAN","description":"WAIVED FEE","amount":"0.00"}""",
                    """{"date":"02 JAN","description":"RENT","amount":"100.00","credit":true,"balance":"900.00"}"""
                )
            ).accounts.single()

        assertThat(account.lines.map { it.credit }).containsExactly(false, false)
    }

    @Test
    fun `should keep accounts apart when their numbers are too short to have a last four`() {
        val accounts =
            read(
                """{"account":"bank","accounts":[{"accountNumber":"12","lines":[$rent]},
                   {"accountNumber":"34","lines":[$salary]}]}"""
            ).accounts

        assertThat(accounts.map { it.lines.size }).containsExactly(1, 1)
    }

    @Test
    fun `should take a blank number or currency as one that is not printed`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) {
                    """{"accounts":[{"accountNumber":"XXXX6789","currency":"SGD ","lines":[$rent]}]}"""
                } else {
                    """{"currency":" sgd","accounts":[{"accountNumber":"","currency":"","lines":[$salary]},
                       {"accountNumber":" ","currency":"","lines":[$rent]}]}"""
                }
            }

        val accounts = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).accounts

        assertThat(accounts.map { it.lines.size }).containsExactly(2, 1)
        assertThat(accounts.map { it.currency }).containsOnly("SGD")
    }

    @Test
    fun `should give a joined account the currency that only its later page prints`() {
        val first = StatementPage.Text("page one")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) {
                    """{"accounts":[{"accountNumber":"XXXX6789","lines":[$rent]}]}"""
                } else {
                    """{"accounts":[{"accountNumber":"XXXX6789","currency":"SGD","lines":[$salary]},
                       {"accountNumber":"XXXX6789","currency":"USD","lines":[$rent]}]}"""
                }
            }

        val accounts = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).accounts

        assertThat(accounts.map { it.currency }).containsExactly("SGD", "USD")
        assertThat(accounts.map { it.lines.size }).containsExactly(2, 1)
    }

    @Test
    fun `should not join a balance in a printed currency to one on the same page that prints none`() {
        val accounts =
            read(
                """{"accounts":[{"accountNumber":"XXXX6789","lines":[$rent]},
                   {"accountNumber":"XXXX6789","currency":"USD","lines":[$salary]}]}"""
            ).accounts

        assertThat(accounts.map { it.currency }).containsExactly(null, "USD")
    }

    /** Reads two pages, the second of which prints a transaction and is answered with each of [replies] in turn. */
    private fun readSecondPage(
        vararg replies: String,
        printed: String = "25 JAN SALARY EXAMPLE 5,000.00 5,900.00"
    ): Pair<List<BankAccount>, Int> {
        val second = StatementPage.Text(printed)
        var asked = 0
        val reader =
            BankStatementReader { _, page ->
                if (page === second) replies[minOf(asked++, replies.lastIndex)] else account(rent)
            }
        val pages = StatementDocument(listOf(StatementPage.Text("28 DEC RENT 100.00"), second))
        return reader.read(pages).accounts to asked
    }

    @Test
    fun `should ask again about a page that prints transactions and came back with none`() {
        val (accounts, asked) = readSecondPage("""{"accounts":[]}""", """{"accounts":[{"lines":[$salary]}]}""")

        assertThat(accounts.single().lines.map { it.description }).containsExactly("RENT", "SALARY EXAMPLE")
        assertThat(asked).isEqualTo(2)
    }

    @Test
    fun `should refuse a statement when a page that prints transactions comes back with none twice`() {
        for (nothing in listOf("""{"accounts":[]}""", """{"accounts":[{"accountNumber":"XXXX1111","lines":[]}]}""")) {
            assertThatThrownBy { readSecondPage(nothing) }
                .isInstanceOf(UnreadableStatementException::class.java)
                .hasMessageContaining("page")
        }
    }

    @Test
    fun `should ask once about a page that prints no transaction, and read the rest`() {
        val (accounts, asked) = readSecondPage("""{"accounts":[]}""", printed = "31 JAN 2027 CLOSING BALANCE 900.00")

        assertThat(accounts.single().lines).hasSize(1)
        assertThat(asked).isEqualTo(1)
    }

    @Test
    fun `should say a card statement is one, though its pages come back with no lines`() {
        val first = StatementPage.Text("02 JAN SHOP 1.00")
        val reader =
            BankStatementReader { _, page ->
                if (page === first) """{"account":"card","accounts":[]}""" else """{"accounts":[]}"""
            }

        assertThatThrownBy { reader.read(StatementDocument(listOf(first, StatementPage.Text("03 JAN SHOP 2.00")))) }
            .hasMessageContaining("card statement")
    }

    @Test
    fun `should not check the lines against a balance taken from the last of them`() {
        val paid = """{"date":"02 JAN","description":"A","amount":"100.00","balance":"900.00"}"""

        val account = read(account(paid, balances = """"openingBalance":"1,000.00",""")).accounts.single()

        assertThat(account.closingBalance).isNull()
        assertThat(account.difference).isNull()
    }
}