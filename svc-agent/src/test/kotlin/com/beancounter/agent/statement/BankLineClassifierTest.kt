package com.beancounter.agent.statement

import com.beancounter.agent.vision.VisionUnavailableException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What kind of money each bank line is, and the category of what was spent. No test here calls a model. */
class BankLineClassifierTest {
    private val categories = listOf(SpendCategory("Food"))
    private val asked = mutableListOf<String>()

    private fun line(
        description: String,
        credit: Boolean = false
    ) = BankLine(description = description, merchantKey = MerchantKey.of(description), credit = credit)

    private fun classify(
        reply: String,
        vararg lines: BankLine,
        categories: List<SpendCategory> = this.categories
    ) = BankLineClassifier { _, page ->
        asked += (page as StatementPage.Text).text
        reply
    }.classify(BankStatementProposal(accounts = listOf(BankAccount(lines = lines.toList()))), categories)
        .accounts
        .single()
        .lines

    @Test
    fun `should give each line its kind, and a category only to what was spent or refunded`() {
        val lines =
            classify(
                """{"lines":[
                  {"id":0,"kind":"EXPENSE","merchant":"Corner Cafe","category":"food"},
                  {"id":1,"kind":"refund","category":"Food"},
                  {"id":2,"kind":"SALARY","category":"Food"},
                  {"id":3,"kind":"TRANSFER","category":"Food"}]}""",
                line("CORNER CAFE"),
                line("CORNER CAFE", credit = true),
                line("GIRO SALARY", credit = true),
                line("WALLET TOP-UP")
            )

        assertThat(lines.map { it.kind })
            .containsExactly(BankLineKind.EXPENSE, BankLineKind.REFUND, BankLineKind.SALARY, BankLineKind.TRANSFER)
        assertThat(lines.map { it.category }).containsExactly("Food", "Food", null, null)
        assertThat(lines.first().merchant).isEqualTo("Corner Cafe")
    }

    @Test
    fun `should not take a kind that goes the other way`() {
        val lines =
            classify(
                """{"lines":[{"id":0,"kind":"SALARY"},{"id":1,"kind":"EXPENSE"}]}""",
                line("A"),
                line("B", credit = true)
            )

        assertThat(lines.map { it.kind }).containsOnly(BankLineKind.UNCLASSIFIED)
    }

    @Test
    fun `should ask the kind even with no categories`() {
        val lines =
            classify(
                """{"lines":[{"id":0,"kind":"TRANSFER"}]}""",
                line("MOVE"),
                categories = emptyList()
            )

        assertThat(lines.single().kind).isEqualTo(BankLineKind.TRANSFER)
    }

    @Test
    fun `should leave every line unclassified when the model does not answer`() {
        val lines = arrayOf(line("A"), line("B", credit = true))
        val down =
            BankLineClassifier { _, _ -> throw VisionUnavailableException("down") }
                .classify(BankStatementProposal(accounts = listOf(BankAccount(lines = lines.toList()))), categories)

        assertThat(classify("no idea", *lines).map { it.kind })
            .containsOnly(BankLineKind.UNCLASSIFIED)
        assertThat(
            down.accounts
                .single()
                .lines
                .map { it.kind }
        ).containsOnly(BankLineKind.UNCLASSIFIED)
    }

    @Test
    fun `should ask once about each payee and direction, without amounts or dates`() {
        val paid = line("TRANSIT 111222").copy(amount = "77.31".toBigDecimal(), printedDate = "09 JAN")

        classify("""{"lines":[]}""", paid, line("TRANSIT 333444"), line("TRANSIT 555666", credit = true))

        assertThat(Regex("\"id\":").findAll(asked.single()).count()).isEqualTo(2)
        assertThat(asked.single()).doesNotContain("77.31", "09 JAN")
    }

    @Test
    fun `should never count a credit card payment as spending, whatever the model says`() {
        val payments =
            listOf(
                "GIRO CREDIT CARD PAYMENT XXXX3333",
                "BILL PAYMENT EXAMPLE BANK CREDIT CARDS",
                "Autopay Credit Card",
                "CREDIT CARD BILL",
                "Bill Payment mBK-EXAMPLE Cards XXXX4444",
                "CREDIT CARD XXXX3333",
                "GIRO CREDIT CARD 123456"
            )
        val wrong =
            payments.indices.joinToString(",") { """{"id":$it,"kind":"EXPENSE","category":"Food"}""" }

        val lines = classify("""{"lines":[$wrong]}""", *payments.map { line(it) }.toTypedArray())
        val unanswered = classify("no idea", *payments.map { line(it) }.toTypedArray())
        val returned =
            classify("""{"lines":[{"id":0,"kind":"REFUND"}]}""", line("CREDIT CARD PAYMENT RETURNED", credit = true))

        assertThat(lines.map { it.kind } + unanswered.map { it.kind } + returned.map { it.kind })
            .containsOnly(BankLineKind.TRANSFER)
        assertThat(lines.map { it.category }).containsOnlyNulls()
    }

    @Test
    fun `should say which lines the bank names as paying a card, not those only the model takes for transfers`() {
        val lines =
            classify(
                """{"lines":[{"id":1,"kind":"TRANSFER"},{"id":3,"kind":"EXPENSE"}]}""",
                line("GIRO CREDIT CARD PAYMENT XXXX3333"),
                line("WALLET TOP-UP"),
                line("CREDIT CARD PAYMENT RETURNED", credit = true),
                line("CREDIT CARD LATE PAYMENT FEE")
            )

        assertThat(lines.map { it.paysCard }).containsExactly(true, false, false, false)
    }

    @Test
    fun `should still count a debit card purchase and a credit card fee as spending`() {
        val lines =
            classify(
                """{"lines":[${(0..3).joinToString(",") { """{"id":$it,"kind":"EXPENSE"}""" }}]}""",
                line("DEBIT CARD PAYMENT CORNER CAFE"),
                line("CARD PAYMENT CORNER CAFE"),
                line("PAYMENT DEBIT CARDS CORNER CAFE"),
                line("CREDIT CARD LATE PAYMENT FEE")
            )

        assertThat(lines.map { it.kind }).containsOnly(BankLineKind.EXPENSE)
    }

    @Test
    fun `should suggest the category of a bank transfer out from the reason printed on it`() {
        val lines =
            classify(
                """{"lines":[
                  {"id":0,"kind":"EXPENSE","merchant":"John","category":"Food"},
                  {"id":1,"kind":"UNCLASSIFIED"}]}""",
                line("Funds Trf - FAST JOHN EXAMPLE OTHR Lunch today"),
                line("Funds Trf - FAST JOHN EXAMPLE OTHR Transfer")
            )

        assertThat(asked.single()).contains("OTHR Lunch today", "OTHR Transfer")
        assertThat(lines.map { it.kind }).containsExactly(BankLineKind.EXPENSE, BankLineKind.UNCLASSIFIED)
        assertThat(lines.map { it.category }).containsExactly("Food", null)
    }

    @Test
    fun `should place a bank transfer out in the category it names, whatever the model says`() {
        val named = listOf("Dad", "Rent", "Rent Parking", "Food").map { SpendCategory(it) }
        val transfers =
            arrayOf(
                line("Funds Trf - FAST Dad OCBC OTHR Transfer"),
                line("Funds Trf - FAST John OTHR rent parking"),
                line("Funds Trf - FAST Daddy Cool OTHR Transfer"),
                line("Funds Trf - FAST John & me OTHR Transfer")
            )

        val unanswered = classify("no idea", *transfers, categories = named)
        val wrong =
            classify("""{"lines":[{"id":0,"kind":"EXPENSE","category":"Food"}]}""", transfers[0], categories = named)

        assertThat(unanswered.map { it.category }).containsExactly("Dad", "Rent Parking", null, null)
        assertThat(unanswered.map { it.kind })
            .containsExactly(
                BankLineKind.EXPENSE,
                BankLineKind.EXPENSE,
                BankLineKind.UNCLASSIFIED,
                BankLineKind.UNCLASSIFIED
            )
        assertThat(wrong.single().category).isEqualTo("Dad")
    }

    @Test
    fun `should not take the bank's own words in a transfer for a category`() {
        val lines =
            classify(
                """{"lines":[]}""",
                line("Funds Trf - FAST JOHN EXAMPLE OTHR Transfer"),
                line("FAST TRANSFER JOHN EXAMPLE"),
                line("Funds Trf - FAST JOHN EXAMPLE OTHR Fast food"),
                categories = listOf(SpendCategory("Transfer"), SpendCategory("Fast"))
            )

        assertThat(lines.map { it.category }).containsExactly(null, null, "Fast")
    }

    @Test
    fun `should never place a line in a category with no name`() {
        val lines =
            classify(
                """{"lines":[{"id":0,"kind":"EXPENSE","category":""},{"id":1,"kind":"EXPENSE","category":" "}]}""",
                line("FAST TRANSFER EXAMPLE LANDLORD"),
                line("CORNER CAFE"),
                categories = listOf(SpendCategory(""), SpendCategory(" "))
            )

        assertThat(lines.map { it.category }).containsOnlyNulls()
        assertThat(lines.map { it.kind }).containsExactly(BankLineKind.UNCLASSIFIED, BankLineKind.EXPENSE)
    }

    @Test
    fun `should leave a bank transfer out unclassified without a category of the user's, however the bank spaces it`() {
        val transfers =
            arrayOf(
                line("FAST TRANSFER EXAMPLE LANDLORD"),
                line("FUNDS  TRF JOHN EXAMPLE"),
                line("FUNDS 123456 TRF JANE EXAMPLE"),
                line("FUNDS TRF-123456 SAVINGS")
            )
        val answers =
            """{"id":0,"kind":"EXPENSE"},{"id":1,"kind":"EXPENSE","category":"Rent"},""" +
                """{"id":2,"kind":"TRANSFER"},{"id":3,"kind":"TRANSFER","category":"Food"}"""

        val lines = classify("""{"lines":[$answers]}""", *transfers)

        assertThat(lines.map { it.kind }).containsOnly(BankLineKind.UNCLASSIFIED)
        assertThat(lines.map { it.category }).containsOnlyNulls()
    }

    @Test
    fun `should still take the kind of a payment to a business over the same network, and of a card payment`() {
        val lines =
            classify(
                """{"lines":[{"id":0,"kind":"EXPENSE"}]}""",
                line("PAYNOW-FAST CORNER CAFE"),
                line("FAST TRANSFER CREDIT CARD PAYMENT")
            )

        assertThat(lines.map { it.kind }).containsExactly(BankLineKind.EXPENSE, BankLineKind.TRANSFER)
    }

    @Test
    fun `should still ask about a transfer in, which can be pay`() {
        val pay = classify("""{"lines":[{"id":0,"kind":"SALARY"}]}""", line("FUNDS TRANSFER PAY NOV", credit = true))

        assertThat(pay.single().kind).isEqualTo(BankLineKind.SALARY)
    }

    @Test
    fun `should know a credit card payment however the bank spaces it`() {
        val lines =
            classify(
                """{"lines":[${(0..2).joinToString(",") { """{"id":$it,"kind":"EXPENSE"}""" }}]}""",
                line("CREDIT  CARD PAYMENT"),
                line("GIRO CREDIT 123456 CARD PAYMENT"),
                line("CREDIT 123456 CARD LATE PAYMENT FEE")
            )

        assertThat(lines.map { it.kind })
            .containsExactly(BankLineKind.TRANSFER, BankLineKind.TRANSFER, BankLineKind.EXPENSE)
    }

    @Test
    fun `should still count a debit card purchase or a card fee as spending however the bank spaces it`() {
        val spent =
            listOf(
                "PAYMENT DEBIT  CARDS CORNER CAFE",
                "PAYMENT DEBIT 123456 CARDS CORNER CAFE",
                "PAYMENT DEBIT-123456 CARDS CORNER CAFE",
                "PAYMENT DEBIT AB123456 CARDS CORNER CAFE",
                "DEBIT  CARD PAYMENT CORNER CAFE",
                "DEBIT CARD PAYMENT CORNER GIFT CARDS",
                "CREDIT  CARD LATE PAYMENT FEE-123456"
            )
        val answers = spent.indices.joinToString(",") { """{"id":$it,"kind":"EXPENSE","category":"Food"}""" }

        // Asked one at a time: some come to the same merchant key.
        val lines = spent.map { classify("""{"lines":[$answers]}""", line(it)).single() }

        assertThat(lines.filter { it.kind != BankLineKind.EXPENSE }.map { it.description }).isEmpty()
        assertThat(lines.map { it.category }).containsOnly("Food")
    }
}