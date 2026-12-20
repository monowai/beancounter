package com.beancounter.agent.csv

import com.beancounter.agent.conversation.ConversationOwner
import com.beancounter.agent.conversation.ConversationTitler
import com.beancounter.auth.model.AuthConstants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * `/agent/csv-mapping` behind the real security chain. Configured as AgentQueryRequestTest
 * so the two share one Spring context. No request here reaches the model.
 */
@SpringBootTest(
    properties = [
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://beancounter.eu.auth0.com/",
        "auth.audience=https://holdsworth.app"
    ]
)
@AutoConfigureMockMvc
class CsvMappingAccessTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var owner: ConversationOwner

    @MockitoBean
    private lateinit var titler: ConversationTitler

    private fun suggest(
        body: String,
        vararg scopes: String
    ) = mockMvc.perform(
        post("/agent/csv-mapping")
            .with(jwt().authorities(scopes.map(::SimpleGrantedAuthority)))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body)
    )

    @Test
    fun `should refuse a caller without an agent scope`() {
        suggest("""{"headers":["Date"],"samples":[]}""", "SCOPE_beancounter:user").andExpect(status().isForbidden)
    }

    @Test
    fun `should refuse a caller with no token`() {
        mockMvc
            .perform(
                post("/agent/csv-mapping")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"headers":["Date"],"samples":[]}""")
            ).andExpect(status().isUnauthorized)
    }

    @Test
    fun `should reject an empty header row from a preview caller`() {
        suggest("""{"headers":[],"samples":[]}""", AuthConstants.SCOPE_PREVIEW).andExpect(status().isBadRequest)
    }
}