package com.beancounter.agent.statement

import com.beancounter.common.utils.BcJson
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** What the reader makes of the model's reply. No test here calls a model. */
class StatementReaderTest {
    private val page = StatementPage.Text("statement text")
    private val text = StatementDocument(listOf(page))

    private fun replying(reply: String) = StatementReader { _, _ -> reply }

    private val shop = """{"date":"02 JAN","description":"SHOP","amount":"1.00"}"""

    private fun card(vararg lines: String) =
        """{"statementDate":"2027-01-15","currency":"SGD","cards":[{"cardNumber":"4000 1234 5678 9012",
           "subTotal":"1,234.50","lines":[${lines.joinToString(",")}]}]}"""

    @Test
    fun `should hand the model the document and an instruction of its own`() {
        val seen = mutableListOf<Pair<String, StatementPage>>()
        val reader =
            StatementReader { instruction, page ->
                seen += instruction to page
                card(shop)
            }

        reader.read(text)

        assertThat(seen.single().second).isSameAs(page)
        assertThat(
            seen.single().first
        ).contains(
            "statementDate",
            "subTotal",
            "previousBalance",
            "payments",
            "\"total\": string",
            "foreignAmount",
            "credit",
            "leave out a field"
        )
    }

    @Test
    fun `should read each page on its own and join a card that runs onto the next page`() {
        val first = StatementPage.Text("page one")
        val second = StatementPage.Text("page two")
        val reader =
            StatementReader { _, page ->
                if (page === first) {
                    """{"issuer":"Example Bank","statementDate":"2027-01-15","currency":"SGD","cards":[
                       {"cardNumber":"4000 1111 2222 3333","lines":[{"date":"28 DEC","description":"SHOP A","amount":"10.00"}]}]}"""
                } else {
                    """{"cards":[{"cardNumber":null,"subTotal":"30.00",
                       "lines":[{"date":"02 JAN","description":"SHOP B","amount":"20.00"}]},
                      {"cardNumber":"4000 1111 2222 4444","subTotal":"5.00",
                       "lines":[{"date":"03 JAN","description":"SHOP C","amount":"5.00"}]}]}"""
                }
            }

        val proposal = reader.read(StatementDocument(listOf(first, second)))

        assertThat(proposal.issuer).isEqualTo("Example Bank")
        assertThat(proposal.cards.map { it.lastFour }).containsExactly("3333", "4444")
        assertThat(proposal.cards.first().subTotal).isEqualByComparingTo("30.00")
        assertThat(
            proposal.cards
                .first()
                .lines
                .map { it.description }
        ).containsExactly("SHOP A", "SHOP B")
        assertThat(
            proposal.cards
                .first()
                .lines
                .map { it.date }
        ).containsExactly(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 2))
    }

    @Test
    fun `should join a card printed in full on one page and masked on the next`() {
        val first = StatementPage.Text("page one")
        val reader =
            StatementReader { _, page ->
                if (page === first) {
                    """{"statementDate":"2027-01-15","cards":[
                       {"cardNumber":"4000 1111 2222 3333","lines":[{"date":"28 DEC","description":"SHOP A","amount":"10.00"}]}]}"""
                } else {
                    """{"cards":[{"cardNumber":"XXXX-XXXX-XXXX-3333",
                       "lines":[{"date":"02 JAN","description":"SHOP B","amount":"20.00"}]}]}"""
                }
            }

        val proposal = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two"))))

        assertThat(
            proposal.cards
                .single()
                .lines
                .map { it.description }
        ).containsExactly("SHOP A", "SHOP B")
    }

    @Test
    fun `should date each line in the statement's year, or the year before for a later month`() {
        val proposal =
            replying(
                card(
                    """{"date":"28 DEC","description":"SHOP A","amount":"10.00"}""",
                    """{"date":"03 Jan","description":"SHOP B","amount":"20.00"}"""
                )
            ).read(text)

        assertThat(proposal.statementDate).isEqualTo(LocalDate.of(2027, 1, 15))
        assertThat(
            proposal.cards
                .single()
                .lines
                .map { it.date }
        ).containsExactly(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 3))
    }

    @Test
    fun `should keep a printed date the reader cannot place, with no date`() {
        val proposal =
            replying(
                """{"cards":[{"lines":[{"date":"15 OCT","description":"SHOP","amount":"1.00"}]},
                   {"lines":[{"date":"15/10","description":"SHOP","amount":"1.00"}]}]}"""
            ).read(text)

        assertThat(proposal.cards.flatMap { it.lines }.map { it.date }).containsOnlyNulls()
        assertThat(proposal.cards.flatMap { it.lines }.map { it.printedDate }).containsExactly("15 OCT", "15/10")
    }

    @Test
    fun `should take a date printed with its year as it is`() {
        val proposal = replying(card("""{"date":"2026-11-30","description":"SHOP","amount":"1.00"}""")).read(text)

        assertThat(
            proposal.cards
                .single()
                .lines
                .single()
                .date
        ).isEqualTo(LocalDate.of(2026, 11, 30))
    }

    @Test
    fun `should keep only the last four digits of a card number`() {
        val proposal = replying(card(shop)).read(text)

        assertThat(proposal.cards.single().lastFour).isEqualTo("9012")
        assertThat(
            replying("""{"cards":[{"cardNumber":"xxxx-xxxx-xxxx-77","lines":[$shop]}]}""")
                .read(text)
                .cards
                .single()
                .lastFour
        ).isNull()
    }

    @Test
    fun `should read amounts as printed and know a credit by its flag or its CR mark`() {
        val lines =
            replying(
                card(
                    """{"date":"02 JAN","description":"SHOP","amount":"1,679.60"}""",
                    """{"date":"02 JAN","description":"REFUND","amount":"25.00 CR"}""",
                    """{"date":"02 JAN","description":"REVERSAL","amount":"5.00","credit":true}""",
                    """{"date":"02 JAN","description":"ADJUSTMENT","amount":"-5.00"}"""
                )
            ).read(text).cards.single().lines

        assertThat(lines.map { it.amount?.toPlainString() }).containsExactly("1679.60", "25.00", "5.00", "5.00")
        assertThat(lines.map { it.credit }).containsExactly(false, true, true, true)
        assertThat(
            replying(card(shop))
                .read(text)
                .cards
                .single()
                .subTotal
        ).isEqualByComparingTo("1234.50")
    }

    /** The one card of a reply printing [balances] around a purchase of 20.00 and a cashback of 4.10. */
    private fun checked(balances: String) =
        replying(
            """{"statementDate":"2027-01-15","cards":[{$balances,"subTotal":"20.00","lines":[
               {"date":"02 JAN","description":"SHOP","amount":"20.00"},
               {"date":"03 JAN","description":"CASHBACK","amount":"4.10 CR"}]}]}"""
        ).read(text).cards.single()

    @Test
    fun `should find no difference when balance, payments and every line come to the printed total`() {
        val card = checked(""""previousBalance":"1,100.00","payments":["18.50 CR","1,081.50"],"total":"15.90"""")

        assertThat(card.total).isEqualByComparingTo("15.90")
        assertThat(card.read).isEqualByComparingTo("15.90")
        assertThat(card.difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should give how far the card as read is above or below its printed total`() {
        val above = checked(""""previousBalance":"0.00","total":"11.80"""")

        assertThat(above.read).isEqualByComparingTo("15.90")
        assertThat(above.difference).isEqualByComparingTo("4.10")
        assertThat(checked(""""previousBalance":"0.00","total":"20.00"""").difference).isEqualByComparingTo("-4.10")
    }

    @Test
    fun `should send the caller the balance as read and its difference`() {
        val card = checked(""""previousBalance":"0.00","total":"11.80"""")

        assertThat(BcJson.objectMapper.writeValueAsString(card)).contains(""""read":15.90""", """"difference":4.10""")
    }

    @Test
    fun `should take a balance or total printed CR as money owed to the card holder`() {
        val card = checked(""""previousBalance":"20.00 CR","total":"4.10 CR"""")

        assertThat(card.total).isEqualByComparingTo("-4.10")
        assertThat(card.difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should not check a card that prints no previous balance or no total`() {
        assertThat(checked(""""total":"15.90"""").difference).isNull()
        assertThat(checked(""""previousBalance":"0.00"""").difference).isNull()
    }

    @Test
    fun `should check a card over every page it runs onto`() {
        val first = StatementPage.Text("page one")
        val reader =
            StatementReader { _, page ->
                if (page === first) {
                    """{"statementDate":"2027-01-15","cards":[{"cardNumber":"4000 1111 2222 3333",
                       "previousBalance":"50.00","payments":["30.00 CR"],"lines":[$shop]}]}"""
                } else {
                    """{"cards":[{"payments":["20.00 CR"],"total":"1.00","lines":[]}]}"""
                }
            }

        val card = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))).cards.single()

        assertThat(card.difference).isEqualByComparingTo("0")
    }

    @Test
    fun `should keep a foreign amount beside the amount charged`() {
        val line =
            replying(
                card(
                    """{"date":"05 JAN","description":"WEB SERVICE","amount":"26.58",
                        "foreignCurrency":"usd","foreignAmount":"19.99"}"""
                )
            ).read(text).cards.single().lines.single()

        assertThat(line.amount).isEqualByComparingTo("26.58")
        assertThat(line.foreignCurrency).isEqualTo("USD")
        assertThat(line.foreignAmount).isEqualByComparingTo("19.99")
    }

    @Test
    fun `should key each line by its merchant`() {
        val line =
            replying(card("""{"date":"05 JAN","description":"TRANSIT 953257275","amount":"2.50"}"""))
                .read(text)
                .cards
                .single()
                .lines
                .single()

        assertThat(line.merchantKey).isEqualTo("TRANSIT")
    }

    @Test
    fun `should mask a long number in a description, as an image is read whole`() {
        val lines =
            replying(
                card(
                    """{"date":"05 JAN","description":"PAYNOW 4000 1234 5678 9012","amount":"2.50"}""",
                    """{"date":"05 JAN","description":"TRANSIT 953257275 SG","amount":"2.50"}""",
                    """{"date":"05 JAN","description":"PAY ME@EXAMPLE.COM","amount":"2.50"}""",
                    """{"date":"05 JAN","description":"DR SMITH CLINIC 123456","amount":"2.50"}"""
                )
            ).read(text).cards.single().lines

        assertThat(lines.map { it.description })
            .containsExactly("PAYNOW XXXX9012", "TRANSIT XXXX7275 SG", "PAY", "DR SMITH CLINIC 123456")
        assertThat(lines.map { it.merchantKey }).containsExactly("PAYNOW", "TRANSIT", "PAY", "DR SMITH CLINIC")
    }

    @Test
    fun `should read a reply wrapped in a code fence`() {
        val proposal = replying("```json\n" + card(shop) + "\n```").read(text)

        assertThat(proposal.currency).isEqualTo("SGD")
        assertThat(replying("```JSON\n" + card(shop) + "\n```\nThe page held one card.").read(text).currency)
            .isEqualTo("SGD")
    }

    @Test
    fun `should read a reply fenced on one line, or with no closing fence`() {
        assertThat(replying("```json" + card(shop) + "```").read(text).currency).isEqualTo("SGD")
        assertThat(replying("```json\n" + card(shop)).read(text).currency).isEqualTo("SGD")
    }

    @Test
    fun `should refuse a statement in which no transaction was found`() {
        assertThatThrownBy { replying("""{"issuer":"Example Bank","currency":"SGD","cards":[]}""").read(text) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("No card transactions")
        assertThatThrownBy { replying(card()).read(text) }.isInstanceOf(UnreadableStatementException::class.java)
    }

    @Test
    fun `should leave out a total with no card to join, and keep a card with no new transactions`() {
        val first = StatementPage.Text("page one")
        val reader =
            StatementReader { _, page ->
                if (page === first) {
                    """{"cards":[{"total":"58.40"}]}"""
                } else {
                    """{"cards":[{"cardNumber":"XXXX3333","lines":[$shop]},
                       {"cardNumber":"XXXX4444","previousBalance":"5.00","total":"5.00"}]}"""
                }
            }

        val proposal = reader.read(StatementDocument(listOf(first, StatementPage.Text("page two"))))

        assertThat(proposal.cards.map { it.lastFour }).containsExactly("3333", "4444")
    }

    @Test
    fun `should refuse a bank account statement, even when a later page looks like a card's`() {
        val first = StatementPage.Text("page one")
        val reader =
            StatementReader { _, page ->
                if (page === first) """{"account":"bank","cards":[]}""" else card(shop)
            }

        assertThatThrownBy { reader.read(StatementDocument(listOf(first, StatementPage.Text("page two")))) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("bank account")
    }

    @Test
    fun `should date a line at the top of a page by the last date heading of the page before`() {
        val first = StatementPage.Text("page one")
        val second = StatementPage.Text("page two")
        val reader =
            StatementReader { _, page ->
                if (page === first) {
                    """{"statementDate":"2027-01-15","lastDate":"6 Jan 2027","cards":[{"lines":[
                       {"date":"7 Jan 2027","description":"SHOP A","amount":"10.00"}]}]}"""
                } else {
                    """{"lastDate":"3 Jan 2027","cards":[{"lines":[
                       {"description":"SHOP B","amount":"20.00"},
                       {"date":"3 Jan 2027","description":"SHOP C","amount":"5.00"}]}]}"""
                }
            }

        val lines =
            reader
                .read(StatementDocument(listOf(first, second)))
                .cards
                .single()
                .lines

        assertThat(lines.map { it.date })
            .containsExactly(LocalDate.of(2027, 1, 7), LocalDate.of(2027, 1, 6), LocalDate.of(2027, 1, 3))
        assertThat(lines[1].printedDate).isEqualTo("6 Jan 2027")
    }

    @Test
    fun `should refuse a reply that is not a statement`() {
        assertThatThrownBy { replying("no idea").read(text) }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessage("The statement could not be read as card transactions")
    }

    private fun readRow(vararg replies: String): Pair<StatementProposal, Int> {
        val second = StatementPage.Text("03 JAN SHOP B 2.00")
        var asked = 0
        val reader =
            StatementReader { _, page ->
                if (page === second) replies[minOf(asked++, replies.lastIndex)] else card(shop)
            }
        return reader.read(StatementDocument(listOf(page, second))) to asked
    }

    @Test
    fun `should ask again about a page that prints transactions, and refuse when it stays empty`() {
        val found = """{"cards":[{"lines":[{"date":"03 JAN","description":"SHOP B","amount":"2.00"}]}]}"""

        val (proposal, asked) = readRow("""{"cards":[]}""", found)

        assertThat(proposal.cards.single().lines).hasSize(2)
        assertThat(asked).isEqualTo(2)
        assertThatThrownBy { readRow("""{"cards":[]}""") }
            .isInstanceOf(UnreadableStatementException::class.java)
            .hasMessageContaining("page")
    }

    @Test
    fun `should take a page of payments to the card as read`() {
        val (proposal, asked) = readRow("""{"cards":[{"payments":["2.00"],"lines":[]}]}""")

        assertThat(proposal.cards.single().lines).hasSize(1)
        assertThat(asked).isEqualTo(1)
    }
}