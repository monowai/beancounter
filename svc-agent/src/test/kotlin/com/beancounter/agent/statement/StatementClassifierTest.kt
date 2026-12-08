package com.beancounter.agent.statement

import com.beancounter.agent.vision.VisionUnavailableException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** How a statement's lines are put in the caller's categories. No test here calls a model. */
class StatementClassifierTest {
    private val categories =
        listOf(
            SpendCategory("Food", "Groceries and dining out"),
            SpendCategory("Transport"),
            SpendCategory("Fitness")
        )

    private fun line(description: String) =
        StatementLine(description = description, merchantKey = MerchantKey.of(description))

    private val proposal =
        StatementProposal(
            cards =
                listOf(
                    StatementCard(lines = listOf(line("TRANSIT 111222333"), line("CORNER CAFE"))),
                    StatementCard(lines = listOf(line("TRANSIT 444555666"), line("MYSTERY LTD")))
                )
        )

    private val asked = mutableListOf<Pair<String, String>>()

    private fun replying(reply: String) =
        StatementClassifier { instruction, document ->
            asked += instruction to (document as StatementPage.Text).text
            reply
        }

    @Test
    fun `should ask once about each merchant, with the caller's categories`() {
        replying("""{"merchants":[]}""").classify(proposal, categories)

        val (instruction, question) = asked.single()
        assertThat(instruction).contains("merchant", "category")
        assertThat(question).contains("Food", "Groceries and dining out", "Transport", "Fitness")
        assertThat(Regex("\"TRANSIT\"").findAll(question).count()).isEqualTo(1)
        assertThat(question).contains("TRANSIT 111222333", "CORNER CAFE", "MYSTERY LTD")
    }

    @Test
    fun `should name each line's merchant and put it in one of the caller's categories`() {
        val classified =
            replying(
                """{"merchants":[
                  {"key":"TRANSIT","merchant":"City Transit","category":"transport"},
                  {"key":"CORNER CAFE","merchant":"Corner Cafe","category":"Food"},
                  {"key":"MYSTERY LTD","merchant":null,"category":null}]}"""
            ).classify(proposal, categories)

        val lines = classified.cards.flatMap { it.lines }
        assertThat(lines.map { it.merchant }).containsExactly("City Transit", "Corner Cafe", "City Transit", null)
        assertThat(lines.map { it.category }).containsExactly("Transport", "Food", "Transport", null)
    }

    @Test
    fun `should leave a line unplaced when the model names a category the caller does not have`() {
        val classified =
            replying("""{"merchants":[{"key":"CORNER CAFE","merchant":"Corner Cafe","category":"Dining"}]}""")
                .classify(proposal, categories)

        val cafe = classified.cards.flatMap { it.lines }.single { it.merchantKey == "CORNER CAFE" }
        assertThat(cafe.merchant).isEqualTo("Corner Cafe")
        assertThat(cafe.category).isNull()
    }

    @Test
    fun `should leave every line unplaced when the reply cannot be read`() {
        val classified = replying("no idea").classify(proposal, categories)

        assertThat(classified.cards.flatMap { it.lines }.map { it.category }).containsOnlyNulls()
        assertThat(classified.cards.flatMap { it.lines }.map { it.merchantKey })
            .containsExactly("TRANSIT", "CORNER CAFE", "TRANSIT", "MYSTERY LTD")
    }

    @Test
    fun `should leave every line unplaced when the model cannot be reached`() {
        val classified =
            StatementClassifier { _, _ -> throw VisionUnavailableException("down") }.classify(proposal, categories)

        assertThat(classified).isEqualTo(proposal)
    }

    @Test
    fun `should never ask about or place a line with no merchant text`() {
        val withBlank =
            StatementProposal(
                cards = listOf(StatementCard(lines = listOf(line("1234567"), line("** 123"), line("CORNER CAFE"))))
            )

        val classified =
            replying(
                """{"merchants":[{"key":"","merchant":"Guess","category":"Food"},
                   {"key":"CORNER CAFE","merchant":"Corner Cafe","category":"Food"}]}"""
            ).classify(withBlank, categories)

        assertThat(asked.single().second).doesNotContain("1234567").contains("CORNER CAFE")
        assertThat(
            classified.cards
                .single()
                .lines
                .map { it.category }
        ).containsExactly(null, null, "Food")
    }

    @Test
    fun `should not ask the model without categories or lines`() {
        val classifier = replying("""{"merchants":[]}""")

        assertThat(classifier.classify(proposal, emptyList())).isEqualTo(proposal)
        assertThat(classifier.classify(StatementProposal(), categories)).isEqualTo(StatementProposal())
        assertThat(asked).isEmpty()
    }
}