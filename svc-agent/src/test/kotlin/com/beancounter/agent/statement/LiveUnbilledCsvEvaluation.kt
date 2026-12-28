package com.beancounter.agent.statement

import com.beancounter.agent.vision.DeepSeekVision
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.time.Duration

/**
 * Asks the real model which column is which in made-up files laid out as different banks do. It
 * costs tokens, so it never runs in a build:
 *
 * ```
 * STATEMENT_LIVE=true DEEPSEEK_BASE_URL=$AI_GATEWAY_URL DEEPSEEK_API_KEY=$AI_GATEWAY_KEY \
 *   AI_MODEL_VISION=deepseek-flash-vision ./gradlew :svc-agent:test --tests '*LiveUnbilledCsvEvaluation'
 * ```
 */
@EnabledIfEnvironmentVariable(named = "STATEMENT_LIVE", matches = "true")
class LiveUnbilledCsvEvaluation {
    private val vision =
        DeepSeekVision(
            RestClient
                .builder()
                .baseUrl(System.getenv("DEEPSEEK_BASE_URL") ?: "https://api.deepseek.com")
                .requestFactory(SimpleClientHttpRequestFactory().apply { setReadTimeout(Duration.ofSeconds(60)) })
                .build(),
            apiKey = System.getenv("DEEPSEEK_API_KEY").orEmpty(),
            model = System.getenv("AI_MODEL_VISION") ?: "deepseek-flash"
        )
    private val reader =
        UnbilledCsvReader {
            instruction,
            page
            ->
            vision.ask(instruction, (page as StatementPage.Text).text)
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("layouts")
    fun `should read the same purchase and refund however a bank lays them out`(
        layout: String,
        csv: String
    ) {
        val proposal = reader.read(checkNotNull(UnbilledCsv.of(csv.toByteArray())) { layout })

        val lines = proposal.cards.flatMap { it.lines }
        assertThat(lines.map { Triple(it.date.toString(), it.amount?.toDouble(), it.credit) })
            .containsExactlyInAnyOrder(
                Triple("2026-01-13", 4.5, false),
                Triple("2026-01-14", 80.0, false),
                Triple("2026-01-15", 3.0, true)
            )
        assertThat(lines.first { it.credit }.description).contains("SHOE SHOP")
    }

    companion object {
        @JvmStatic
        fun layouts() =
            listOf(
                arrayOf(
                    "debit and credit columns, type and status",
                    """
                    Card Transaction Details For:,Sample 4111-2222-3333-1234
                    Credit Limit:,SGD 10000
                    Transaction Date,Transaction Posting Date,Transaction Description,Transaction Type,Transaction Status,Debit Amount,Credit Amount
                    13 Jan 2026,14 Jan 2026,CORNER CAFE,PURCHASE,Settled,4.5,
                    14 Jan 2026,15 Jan 2026,SHOE SHOP,PURCHASE,Settled,80,
                    15 Jan 2026,16 Jan 2026,SHOE SHOP,REFUND & CREDITS,Settled,,3
                    15 Jan 2026,16 Jan 2026,OFFSET WITH POINTS,LOYALTY & REWARDS,Settled,,20
                    16 Jan 2026,16 Jan 2026,AUTOPAY,PAYMENT,Settled,,90
                    """
                ),
                arrayOf(
                    "one signed column, purchases negative, month first",
                    """
                    Transaction Date,Post Date,Description,Category,Type,Amount,Memo
                    01/13/2026,01/14/2026,CORNER CAFE,Food & Drink,Sale,-4.50,
                    01/14/2026,01/15/2026,SHOE SHOP,Shopping,Sale,-80.00,
                    01/15/2026,01/16/2026,SHOE SHOP,Shopping,Return,3.00,
                    01/16/2026,01/16/2026,BILL PAID ONLINE,,Payment,90.00,
                    """
                ),
                arrayOf(
                    "original and billed amounts, a balance",
                    """
                    Txn Date,Narrative,Original Currency,Original Amount,Billed Amount (NZD),Balance
                    13/01/2026,CORNER CAFE,NZD,4.50,4.50,104.50
                    14/01/2026,SHOE SHOP,USD,48.00,80.00,184.50
                    15/01/2026,SHOE SHOP REFUND,NZD,-3.00,-3.00,181.50
                    """
                ),
                arrayOf(
                    "a direction column",
                    """
                    Card,Type,Amount,Details,TransactionDate,ProcessedDate
                    4111-****-****-1234,D,4.50,CORNER CAFE,13/01/2026,14/01/2026
                    4111-****-****-1234,D,80.00,SHOE SHOP,14/01/2026,15/01/2026
                    4111-****-****-1234,C,3.00,SHOE SHOP,15/01/2026,16/01/2026
                    """
                ),
                arrayOf(
                    "no column names",
                    """
                    13/01/2026,4.50,CORNER CAFE
                    14/01/2026,80.00,SHOE SHOP
                    15/01/2026,-3.00,SHOE SHOP
                    """
                )
            ).map { (layout, csv) -> arrayOf(layout, csv.trimIndent()) }
    }
}