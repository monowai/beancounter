package com.beancounter.event.corporate

import com.beancounter.auth.AutoConfigureMockAuth
import com.beancounter.auth.client.LoginService
import com.beancounter.auth.model.AuthConstants
import com.beancounter.client.services.PortfolioServiceClient
import com.beancounter.common.event.CorporateEvent
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.event.backfill.BackFillService
import com.beancounter.event.backfill.EventLoader
import com.beancounter.event.distribution.EventDistribution
import com.beancounter.event.utils.TestHelpers
import com.beancounter.event.utils.stubServiceLogin
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/**
 * Corporate actions come from the data feeds and apply to every holder. A user has them applied to
 * a portfolio they may change; what reaches further is for an administrator or a service.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockAuth
@AutoConfigureMockMvc
class CorporateEventAccessTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var loginService: LoginService

    @MockitoBean
    private lateinit var eventDistribution: EventDistribution

    @MockitoBean
    private lateinit var backFillService: BackFillService

    @MockitoBean
    private lateinit var eventLoader: EventLoader

    @MockitoBean
    private lateinit var portfolioService: PortfolioServiceClient

    @Autowired
    private lateinit var eventStore: CorporateEventStore

    @Autowired
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun login() = loginService.stubServiceLogin()

    @Test
    fun `should not let a user create, delete or apply events beyond a portfolio of theirs`() {
        val event = eventStore.save(TestHelpers.createTestCorporateEvent(assetCode = "user-refused"))
        val created = TestHelpers.createTestCorporateEvent(assetCode = "user-created")

        val answers = beyondOnePortfolio(event, created).map { statusOf(it, AuthConstants.SCOPE_USER) }

        assertThat(answers).containsOnly(FORBIDDEN)
        assertThat(eventStore.forAsset(event.assetId).map { it.id }).containsExactly(event.id)
        assertThat(eventStore.forAsset(created.assetId)).isEmpty()
        verifyNoInteractions(eventDistribution, eventLoader, backFillService)
    }

    @ParameterizedTest
    @ValueSource(strings = [AuthConstants.SCOPE_ADMIN, AuthConstants.SCOPE_SYSTEM])
    fun `should let an administrator and a service create, delete and apply events for every holder`(scope: String) {
        val event = eventStore.save(TestHelpers.createTestCorporateEvent(assetCode = "applied-$scope"))
        val created = TestHelpers.createTestCorporateEvent(assetCode = "created-$scope")

        val answers = beyondOnePortfolio(event, created).map { statusOf(it, scope) }

        assertThat(answers).containsExactly(OK, OK, OK, CREATED, OK)
        assertThat(eventStore.forAsset(event.assetId)).isEmpty()
        assertThat(eventStore.forAsset(created.assetId)).hasSize(1)
        verify(eventDistribution).processEvent(argThat { id == event.id }, isNull(), isNull())
        verify(eventLoader).loadEvents(TODAY)
        verify(eventLoader).backFillEvents(TODAY, TODAY)
    }

    @Test
    fun `should let a user apply an event to a portfolio they may change and to no other`() {
        val event = eventStore.save(TestHelpers.createTestCorporateEvent(assetCode = "one-portfolio"))
        val own = TestHelpers.createTestPortfolio(id = "own")
        whenever(portfolioService.getWritablePortfolio(own.id)).thenReturn(own)
        whenever(portfolioService.getWritablePortfolio("viewed")).thenThrow(ForbiddenException("You cannot change it"))

        val answers =
            listOf("viewed", own.id).map {
                statusOf(post("/{eventId}", event.id).param("portfolioId", it), AuthConstants.SCOPE_USER)
            }

        assertThat(answers).containsExactly(FORBIDDEN, OK)
        verify(eventDistribution).processEvent(argThat { id == event.id }, isNull(), eq(own.id))
    }

    /** Reprocess, load and backfill for every holder, then create and delete: the delete is last. */
    private fun beyondOnePortfolio(
        event: CorporateEvent,
        created: CorporateEvent
    ): List<MockHttpServletRequestBuilder> =
        listOf(
            post("/{eventId}", event.id),
            post("/load"),
            post("/backfill"),
            post("/events")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(created)),
            delete("/asset/{assetId}", event.assetId)
        )

    private fun statusOf(
        request: MockHttpServletRequestBuilder,
        scope: String
    ): Int =
        mockMvc
            .perform(request.with(jwt().authorities(SimpleGrantedAuthority(scope))))
            .andReturn()
            .response.status

    private companion object {
        const val TODAY = "today"
        const val OK = 200
        const val CREATED = 201
        const val FORBIDDEN = 403
    }
}