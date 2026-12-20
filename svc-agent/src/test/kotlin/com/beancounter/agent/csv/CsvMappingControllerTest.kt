package com.beancounter.agent.csv

import com.beancounter.agent.TurnFailure
import com.beancounter.agent.config.AgentScopeAuthorizer
import com.beancounter.agent.vision.ReadGate
import com.beancounter.agent.vision.ReadRefusalAdvice
import com.beancounter.auth.model.AuthConstants
import com.beancounter.common.exception.GlobalExceptionHandler
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.http.MediaType
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.ResourceAccessException
import java.net.SocketTimeoutException

private const val REQUEST =
    """{"headers":["Trade Date","Action","Symbol","Notes"],"samples":[["03/02/2025","Bought","AAPL","x"]]}"""

/** `/agent/csv-mapping` over HTTP: who may ask, what is a bad request, and what a bad reply becomes. */
class CsvMappingControllerTest {
    private val asked = mutableListOf<Pair<String, String>>()
    private var reply =
        """{"columns":["Date","Type","Code",null],"typeValues":{"Bought":"BUY"},
           "dateFormat":"DD/MM/YYYY","market":"US"}"""
    private var failure: RuntimeException? = null
    private val mvc =
        MockMvcBuilders
            .standaloneSetup(
                CsvMappingController(
                    CsvMappingSuggester { system, user ->
                        asked += system to user
                        failure?.let { throw it }
                        reply
                    },
                    AgentScopeAuthorizer(),
                    // Admission is the access test's: here every caller is admitted.
                    mock<ReadGate>()
                )
            ).setControllerAdvice(GlobalExceptionHandler(), ReadRefusalAdvice())
            .build()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticateAs(vararg authorities: String) {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("test-user", "n/a", authorities.map(::SimpleGrantedAuthority))
    }

    private fun suggest(body: String = REQUEST) =
        mvc.perform(post("/agent/csv-mapping").contentType(MediaType.APPLICATION_JSON).content(body))

    @Test
    fun `should answer the suggested mapping in the shape bc-view reads`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW)

        suggest()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.columns.length()").value(4))
            .andExpect(jsonPath("$.data.columns[0]").value("Date"))
            .andExpect(jsonPath("$.data.columns[3]").value(nullValue()))
            .andExpect(jsonPath("$.data.typeValues.Bought").value("BUY"))
            .andExpect(jsonPath("$.data.dateFormat").value("DD/MM/YYYY"))
            .andExpect(jsonPath("$.data.market").value("US"))
        val (system, user) = asked.single()
        assertThat(system).isEqualTo(CsvMappingPrompt.SYSTEM)
        assertThat(user).contains("\"Trade Date\"").contains("\"Bought\"")
    }

    @Test
    fun `should reject a body without headers or with bad rows`() {
        authenticateAs(AuthConstants.SCOPE_AI)
        val tooWide = (1..61).joinToString(",", "[", "]") { "\"c$it\"" }
        val tooMany = (1..21).joinToString(",", "[", "]") { "[\"r$it\"]" }

        listOf(
            """{"samples":[]}""",
            """{"headers":[],"samples":[]}""",
            """{"headers":$tooWide,"samples":[]}""",
            """{"headers":["Date",null],"samples":[]}""",
            """{"headers":["Date"],"samples":[["x",null]]}""",
            """{"headers":["Date"],"samples":$tooMany}""",
            """{"headers":["Date"],"samples":[$tooWide]}""",
            """{"headers":["Date"],"samples":"nope"}""",
            "not json"
        ).forEach { body -> suggest(body).andExpect(status().isBadRequest) }
        assertThat(asked).isEmpty()
    }

    @Test
    fun `should answer 502 could-not-suggest when the reply is not a mapping`() {
        authenticateAs(AuthConstants.SCOPE_AI)
        reply = """{"columns":["Date"],"dateFormat":"whenever"}"""

        suggest()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value(CsvMappingSuggester.COULD_NOT_SUGGEST))
            .andExpect(jsonPath("$.message").value(CsvMappingSuggester.COULD_NOT_SUGGEST_MESSAGE))
    }

    @Test
    fun `should answer 502 could-not-suggest when the model call fails`() {
        authenticateAs(AuthConstants.SCOPE_AI)
        failure = NonTransientAiException("500 - upstream broke")

        suggest()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value(CsvMappingSuggester.COULD_NOT_SUGGEST))
    }

    @Test
    fun `should keep the provider quota, rate and timeout codes`() {
        authenticateAs(AuthConstants.SCOPE_AI)

        failure = NonTransientAiException("402 - Insufficient Balance")
        suggest().andExpect(status().isPaymentRequired).andExpect(jsonPath("$.code").value(TurnFailure.PROVIDER_QUOTA))
        failure = TransientAiException("429 - Too Many Requests")
        suggest().andExpect(status().isTooManyRequests).andExpect(jsonPath("$.code").value(TurnFailure.PROVIDER_RATE))
        failure = ResourceAccessException("I/O error", SocketTimeoutException("Read timed out"))
        suggest().andExpect(status().isGatewayTimeout).andExpect(jsonPath("$.code").value(TurnFailure.PROVIDER_TIMEOUT))
    }
}