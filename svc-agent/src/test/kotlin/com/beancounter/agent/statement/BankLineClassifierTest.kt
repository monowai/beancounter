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

        assertThat(lines.map { it.kind }).containsExactly(BankLineKind.EXPENSE, BankLineKind.INCOME)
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
    fun `should show money out as spending and money in as income when the model does not answer`() {
        val lines = arrayOf(line("A"), line("B", credit = true))
        val down =
            BankLineClassifier { _, _ -> throw VisionUnavailableException("down") }
                .classify(BankStatementProposal(accounts = listOf(BankAccount(lines = lines.toList()))), categories)

        assertThat(classify("no idea", *lines).map { it.kind })
            .containsExactly(BankLineKind.EXPENSE, BankLineKind.INCOME)
        assertThat(
            down.accounts
                .single()
                .lines
                .map { it.kind }
        ).containsExactly(BankLineKind.EXPENSE, BankLineKind.INCOME)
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
                "Bill Payment mBK-EXAMPLE Cards XXXX4444"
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
    fun `should still count a debit card purchase and a credit card fee as spending`() {
        val lines =
            classify(
                "no idea",
                line("DEBIT CARD PAYMENT CORNER CAFE"),
                line("CARD PAYMENT CORNER CAFE"),
                line("PAYMENT DEBIT CARDS CORNER CAFE"),
                line("CREDIT CARD LATE PAYMENT FEE")
            )

        assertThat(lines.map { it.kind }).containsOnly(BankLineKind.EXPENSE)
    }
}