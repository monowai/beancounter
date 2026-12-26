package com.beancounter.agent.statement

import com.beancounter.agent.vision.DeepSeekVision
import com.beancounter.common.utils.BcJson
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * Reads a real statement, one a person chooses, with the real model, and classifies it into the
 * standard categories. It costs tokens and sends the statement to the model, so it never runs in
 * a build, and no statement is kept in the repository:
 *
 * ```
 * STATEMENT_LIVE=true STATEMENT_FILE=/path/to/statement.pdf STATEMENT_REPORT=/tmp/report.json \
 *   DEEPSEEK_BASE_URL=$AI_GATEWAY_URL DEEPSEEK_API_KEY=$AI_GATEWAY_KEY AI_MODEL_VISION=deepseek-flash-vision \
 *   ./gradlew :svc-agent:test --tests '*LiveStatementEvaluation'
 * ```
 *
 * It fails when a card that prints its balances does not come to its printed total. The proposal is written to `STATEMENT_REPORT` for a person to read.
 */
@EnabledIfEnvironmentVariable(named = "STATEMENT_LIVE", matches = "true")
class LiveStatementEvaluation {
    private val vision =
        DeepSeekVision(
            RestClient
                .builder()
                .baseUrl(System.getenv("DEEPSEEK_BASE_URL") ?: "https://api.deepseek.com")
                .requestFactory(SimpleClientHttpRequestFactory().apply { setReadTimeout(Duration.ofSeconds(180)) })
                .build(),
            apiKey = System.getenv("DEEPSEEK_API_KEY").orEmpty(),
            model = System.getenv("AI_MODEL_VISION") ?: "deepseek-flash"
        )
    private val model =
        StatementModel { instruction, page ->
            when (page) {
                is StatementPage.Text -> vision.ask(instruction, page.text)
                is StatementPage.Image -> vision.ask(instruction, listOf(page.image))
            }
        }

    /** The standard categories, as a new user has them. */
    private val categories =
        listOf(
            SpendCategory("Housing", "Rates, management fees, insurance, maintenance"),
            SpendCategory("Food", "Groceries and dining out"),
            SpendCategory("Transport", "Vehicle, fuel, public transport, ride-share"),
            SpendCategory("Utilities", "Power, water, internet, phone"),
            SpendCategory("Healthcare", "Medical, dental, vision, insurance"),
            SpendCategory("Entertainment", "Leisure, subscriptions, hobbies"),
            SpendCategory("Other", "Miscellaneous and uncategorised expenses"),
            SpendCategory("Travel", "Flights, trips and holiday stays"),
            SpendCategory("Subscriptions", "Streaming, software and memberships")
        )

    /** Set `STATEMENT_KIND=BANK` for a bank account statement. */
    @Test
    @EnabledIfEnvironmentVariable(named = "STATEMENT_KIND", matches = "BANK")
    fun `should read a real bank statement that comes to each account's closing balance`() {
        val statement = Files.readAllBytes(Path.of(System.getenv("STATEMENT_FILE")))
        val document = checkNotNull(StatementDocument.of(statement, consent = true, kind = StatementKind.BANK))

        val proposal = StatementReads(model).bank.read(document, categories)

        report(proposal)
        proposal.accounts.forEach { account ->
            account.difference?.let { assertThat(it).`as`("account ${account.lastFour}").isEqualByComparingTo("0") }
        }
    }

    private fun report(proposal: Any) {
        System.getenv("STATEMENT_REPORT")?.let {
            Files.writeString(
                Path.of(it),
                BcJson.objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(proposal)
            )
        }
    }

    @Test
    @DisabledIfEnvironmentVariable(named = "STATEMENT_KIND", matches = "BANK")
    fun `should read a real statement that comes to each card's printed total`() {
        val statement = Files.readAllBytes(Path.of(System.getenv("STATEMENT_FILE")))
        val document = checkNotNull(StatementDocument.of(statement, consent = true))

        println("Pages read: ${document.pages.size}")
        val proposal = StatementReads(model).card.read(document, categories)

        report(proposal)
        proposal.cards.forEach { card ->
            card.difference?.let { assertThat(it).`as`("card ${card.lastFour}").isEqualByComparingTo("0") }
        }
    }
}