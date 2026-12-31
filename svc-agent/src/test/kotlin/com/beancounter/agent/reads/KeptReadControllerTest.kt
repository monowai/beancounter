package com.beancounter.agent.reads

import com.beancounter.agent.conversation.ConversationOwner
import com.beancounter.agent.conversation.ConversationTitler
import com.beancounter.agent.quota.AgentQuota
import com.beancounter.agent.quota.AgentQuotaLimit
import com.beancounter.agent.quota.AgentQuotaLimitRepository
import com.beancounter.agent.statement.BankLineClassifier
import com.beancounter.agent.statement.StatementClassifier
import com.beancounter.agent.statement.StatementController
import com.beancounter.agent.statement.statementPdf
import com.beancounter.agent.vision.DeepSeekVision
import com.beancounter.agent.vision.ReadGate
import com.beancounter.agent.vision.Screenshot
import com.beancounter.agent.vision.VisionUnavailableException
import com.beancounter.auth.model.AuthConstants
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private val PNG = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 2, 3)
private val PDF = statementPdf(listOf("VISA 4111 2222 3333 1234\n02 JAN CORNER CAFE 4.50"))
private const val STATEMENT_REPLY =
    """{"issuer":"Example Bank","cards":[{"cardNumber":"1234",
       "lines":[{"date":"02 JAN","description":"CORNER CAFE","amount":"4.50"}]}]}"""
private const val CLASSIFIER_REPLY =
    """{"merchants":[{"key":"CORNER CAFE","merchant":"Corner Cafe","category":"Food"}]}"""
private const val SCREENSHOT_REPLY =
    """{"documentType":"HOLDINGS","brokerName":"Charles Schwab","rows":[{"code":"AAPL","quantity":42}]}"""
private const val POLLS = 250
private const val POLL_MILLIS = 20L
private const val HOLD_SECONDS = 10L

/**
 * Kept reads end to end: the file is checked on the request, read on in the server, and its
 * outcome fetched later by id, by its owner only. Only the vision model and the svc-data
 * `/me` lookup are stubbed; the quota and the store are real.
 */
@MockitoBean(types = [JwtDecoder::class])
@SpringBootTest(
    properties = [
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.test/",
        "auth.audience=https://holdsworth.app",
        "agent.reads.purge-cron=-"
    ]
)
@AutoConfigureMockMvc
class KeptReadControllerTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var quota: AgentQuota

    @Autowired
    private lateinit var limits: AgentQuotaLimitRepository

    @Autowired
    private lateinit var rows: AgentReadRepository

    @Autowired
    private lateinit var retention: KeptReadRetention

    @Autowired
    private lateinit var clock: Clock

    @MockitoBean
    private lateinit var owner: ConversationOwner

    @MockitoBean
    private lateinit var titler: ConversationTitler

    @MockitoBean
    private lateinit var vision: DeepSeekVision

    private val me = UUID.randomUUID().toString()
    private val other = UUID.randomUUID().toString()
    private val modelCalls = mutableListOf<String>()

    @BeforeEach
    fun stubTheModel() {
        whenever(owner.id()).thenReturn(me)
        answerWith { instruction ->
            if (instruction == StatementClassifier.INSTRUCTION) CLASSIFIER_REPLY else STATEMENT_REPLY
        }
        whenever(vision.read(any(), any())).doAnswer {
            modelCalls += "screenshot"
            SCREENSHOT_REPLY
        }
    }

    private fun answerWith(reply: (String) -> String) {
        whenever(vision.ask(any(), any<String>())).doAnswer {
            modelCalls += "text"
            reply(it.getArgument(0))
        }
        whenever(vision.ask(any(), any<List<Screenshot>>())).doAnswer {
            modelCalls += "image"
            reply(it.getArgument(0))
        }
    }

    private fun previewUser(): RequestPostProcessor =
        jwt().authorities(
            SimpleGrantedAuthority(AuthConstants.SCOPE_PREVIEW),
            SimpleGrantedAuthority(AuthConstants.SCOPE_VERIFIED)
        )

    private fun serviceCaller(): RequestPostProcessor =
        jwt().authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_SYSTEM))

    private fun file(bytes: ByteArray = PDF) = MockMultipartFile("file", "statement", "application/pdf", bytes)

    private val categories =
        MockMultipartFile("categories", "", MediaType.APPLICATION_JSON_VALUE, """[{"name":"Food"}]""".toByteArray())

    private fun statement(
        path: String = "/agent/reads/statement",
        bytes: ByteArray = PDF,
        user: RequestPostProcessor = previewUser()
    ) = multipart(path).file(file(bytes)).file(categories).with(user)

    private fun started(request: org.springframework.test.web.servlet.RequestBuilder): String {
        val body =
            mockMvc
                .perform(request)
                .andExpect(status().isAccepted)
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn()
                .response.contentAsString
        return JsonPath.read(body, "$.id")
    }

    /** The read's outcome once it is no longer pending, polled for a bounded time. */
    private fun settled(
        id: String,
        user: RequestPostProcessor = previewUser()
    ): MvcResult {
        repeat(POLLS) {
            val result = mockMvc.perform(get("/agent/reads/$id").with(user)).andReturn()
            if (result.response.status != HttpStatus.ACCEPTED.value()) return result
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("The read $id was still pending")
    }

    // An unmetered caller: the quota plays no part in how many reads may run.
    private fun screenshot() = multipart("/agent/reads/screenshot").file(file(PNG)).with(serviceCaller())

    private fun keptRows() = rows.findAll().filter { it.ownerId == me }

    @Test
    fun `should keep a statement read and answer it later with the proposal the synchronous read gives`() {
        val synchronous =
            mockMvc
                .perform(statement(path = "/agent/statement", user = serviceCaller()))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString

        val id = started(statement(user = serviceCaller()))
        val kept = settled(id, serviceCaller())

        assertThat(kept.response.status).isEqualTo(HttpStatus.OK.value())
        assertThat(kept.response.contentAsString).isEqualTo(synchronous)
        assertThat(JsonPath.read<String>(kept.response.contentAsString, "$.cards[0].lines[0].category"))
            .isEqualTo("Food")
    }

    @Test
    fun `should keep a bank statement read and answer it with each line's kind and category`() {
        answerWith { instruction ->
            if (instruction == BankLineClassifier.INSTRUCTION) {
                """{"lines":[{"id":0,"kind":"EXPENSE","category":"Food"}]}"""
            } else {
                """{"account":"bank","accounts":[{"accountNumber":"1234","openingBalance":"10.00","closingBalance":"5.50",
                   "lines":[{"date":"02 JAN","description":"CORNER CAFE","amount":"4.50"}]}]}"""
            }
        }

        val kept = settled(started(statement(path = "/agent/reads/bank-statement")))

        val body = kept.response.contentAsString
        assertThat(kept.response.status).isEqualTo(HttpStatus.OK.value())
        assertThat(JsonPath.read<String>(body, "$.accounts[0].lines[0].kind")).isEqualTo("EXPENSE")
        assertThat(JsonPath.read<String>(body, "$.accounts[0].lines[0].category")).isEqualTo("Food")
        assertThat(JsonPath.read<Double>(body, "$.accounts[0].difference")).isZero()
        assertThat(quota.statusOf(me).used).isEqualTo(1)
        mockMvc
            .perform(multipart("/agent/reads/bank-statement").file(file()).with(jwt()))
            .andExpect(status().isForbidden)
    }

    @Test
    fun `should keep a screenshot read and answer it later with its proposal`() {
        val id = started(multipart("/agent/reads/screenshot").file(file(PNG)).with(previewUser()))

        val kept = settled(id)

        assertThat(kept.response.status).isEqualTo(HttpStatus.OK.value())
        assertThat(JsonPath.read<String>(kept.response.contentAsString, "$.brokerName")).isEqualTo("Charles Schwab")
        assertThat(quota.statusOf(me).used).isEqualTo(1)
    }

    @Test
    fun `should count a kept read once, when it is answered`() {
        val id = started(statement())

        assertThat(settled(id).response.status).isEqualTo(HttpStatus.OK.value())
        assertThat(quota.statusOf(me).used).isEqualTo(1)
        assertThat(keptRows().single().body).doesNotContain("%PDF")
    }

    @Test
    fun `should refuse before the model, at once and keeping nothing, what the synchronous read refuses`() {
        mockMvc
            .perform(statement(bytes = PNG))
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("$.code").value(StatementController.IMAGE_CONSENT))
        mockMvc
            .perform(statement(bytes = ByteArray(ReadGate.MAX_BYTES + 1)))
            .andExpect(status().isContentTooLarge)
        mockMvc
            .perform(
                multipart("/agent/reads/screenshot").file(file("PK\u0003\u0004".toByteArray())).with(previewUser())
            ).andExpect(status().isUnsupportedMediaType)

        limits.save(AgentQuotaLimit(ownerId = me, weeklyLimit = 1, updatedAt = clock.instant()))
        quota.spend(me)
        mockMvc.perform(statement()).andExpect(status().isTooManyRequests)

        mockMvc
            .perform(multipart("/agent/reads/statement").file(file()).with(jwt()))
            .andExpect(status().isForbidden)

        assertThat(keptRows()).isEmpty()
        assertThat(modelCalls).isEmpty()
    }

    @Test
    fun `should answer an unavailable model as a failed read and not count it`() {
        answerWith { throw VisionUnavailableException("down") }

        val failed = settled(started(statement()))

        assertThat(failed.response.status).isEqualTo(HttpStatus.BAD_GATEWAY.value())
        assertThat(JsonPath.read<String>(failed.response.contentAsString, "$.code"))
            .isEqualTo(ReadGate.VISION_UNAVAILABLE)
        assertThat(quota.statusOf(me).used).isZero()
    }

    @Test
    fun `should answer an unreadable reply as a failed read with its reason`() {
        answerWith { "no idea" }

        val failed = settled(started(statement()))

        assertThat(failed.response.status).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT.value())
        assertThat(JsonPath.read<String>(failed.response.contentAsString, "$.message")).isNotBlank()
        assertThat(quota.statusOf(me).used).isZero()
    }

    @Test
    fun `should show and delete a read for its owner only`() {
        val id = started(statement())
        settled(id)

        whenever(owner.id()).thenReturn(other)
        mockMvc.perform(get("/agent/reads/$id").with(previewUser())).andExpect(status().isNotFound)
        mockMvc.perform(delete("/agent/reads/$id").with(previewUser())).andExpect(status().isNotFound)

        whenever(owner.id()).thenReturn(me)
        mockMvc.perform(delete("/agent/reads/$id").with(previewUser())).andExpect(status().isNoContent)
        mockMvc.perform(get("/agent/reads/$id").with(previewUser())).andExpect(status().isNotFound)
        mockMvc.perform(get("/agent/reads/unknown").with(previewUser())).andExpect(status().isNotFound)
    }

    @Test
    fun `should answer a read left pending past the abandon time as interrupted`() {
        val lost =
            rows.save(
                AgentRead(
                    ownerId = me,
                    subject = "statement",
                    status = ReadStatus.PENDING,
                    createdAt = clock.instant().minus(Duration.ofMinutes(11))
                )
            )
        val waiting =
            rows.save(
                AgentRead(ownerId = me, subject = "statement", status = ReadStatus.PENDING, createdAt = clock.instant())
            )

        mockMvc
            .perform(get("/agent/reads/${lost.id}").with(previewUser()))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value(ReadGate.VISION_UNAVAILABLE))
            .andExpect(jsonPath("$.message").value(KeptReads.INTERRUPTED))
        mockMvc
            .perform(get("/agent/reads/${waiting.id}").with(previewUser()))
            .andExpect(status().isAccepted)
            .andExpect(content().json("""{"id":"${waiting.id}","status":"PENDING"}"""))
        // Settled once answered: a read that finishes late cannot turn an interrupted answer into a proposal.
        assertThat(rows.findById(lost.id).orElseThrow().status).isEqualTo(ReadStatus.FAILED)
        assertThat(rows.settle(lost.id, ReadStatus.DONE, HttpStatus.OK.value(), "{}")).isZero()
    }

    @Test
    fun `should fail loudly, not answer success, for a settled read that lost its outcome`() {
        val broken =
            rows.save(
                AgentRead(ownerId = me, subject = "statement", status = ReadStatus.DONE, createdAt = clock.instant())
            )

        mockMvc
            .perform(get("/agent/reads/${broken.id}").with(previewUser()))
            .andExpect(status().isInternalServerError)
    }

    @Test
    fun `should refuse a new read while the owner has as many running as are allowed until one ends`() {
        val held = CountDownLatch(1)
        whenever(vision.read(any(), any())).doAnswer {
            held.await(HOLD_SECONDS, TimeUnit.SECONDS)
            SCREENSHOT_REPLY
        }
        val running = List(KeptReads.MAX_PENDING) { started(screenshot()) }
        val kept = keptRows().size

        // Deleting a running read does not free its place: its model call still runs.
        mockMvc.perform(delete("/agent/reads/${running.first()}").with(previewUser())).andExpect(status().isNoContent)
        mockMvc
            .perform(screenshot())
            .andExpect(status().isTooManyRequests)
            .andExpect(jsonPath("$.code").value(KeptReads.READS_PENDING))
        assertThat(keptRows()).hasSize(kept - 1)

        held.countDown()
        running.drop(1).forEach { settled(it) }
        assertThat(settled(started(screenshot())).response.status).isEqualTo(HttpStatus.OK.value())
    }

    @Test
    fun `should purge reads older than the retention and keep newer ones`() {
        val old =
            rows.save(
                AgentRead(
                    ownerId = me,
                    subject = "statement",
                    status = ReadStatus.DONE,
                    httpStatus = HttpStatus.OK.value(),
                    body = "{}",
                    createdAt = clock.instant().minus(Duration.ofHours(25))
                )
            )
        val recent =
            rows.save(
                AgentRead(
                    ownerId = me,
                    subject = "statement",
                    status = ReadStatus.DONE,
                    httpStatus = HttpStatus.OK.value(),
                    body = "{}",
                    createdAt = clock.instant().minus(Duration.ofHours(23))
                )
            )

        retention.purge()

        assertThat(keptRows().map { it.id }).containsExactly(recent.id).doesNotContain(old.id)
    }
}