package com.beancounter.agent.statement

import com.beancounter.agent.TurnMetering
import com.beancounter.agent.config.AgentScopeAuthorizer
import com.beancounter.agent.conversation.ConversationOwner
import com.beancounter.agent.quota.TurnQuota
import com.beancounter.agent.vision.ReadGate
import com.beancounter.agent.vision.ReadRefusal
import com.beancounter.agent.vision.VisionUnavailableException
import com.beancounter.auth.model.AuthConstants
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.server.ResponseStatusException

private const val OWNER = "owner-1"
private val PNG = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 2, 3)
private val PDF =
    statementPdf(
        listOf("MR JOHN EXAMPLE\n123 SAMPLE STREET\nVISA 4111 2222 3333 1234\n02 JAN SHOP 1.00")
    )

private val UNBILLED =
    """
    "Card Transaction Details For:","Sample Card 4111-2222-3333-1234"
    "Transactions as at:","28 Jan 2026"
    "Credit Limit:","SGD 10000"
    "Transaction Date","Transaction Description","Transaction Type","Transaction Status","Debit Amount","Credit Amount"
    "02 Jan 2026","CORNER CAFE SINGAPORE SG","PURCHASE","Settled","4.5",""
    """.trimIndent().toByteArray()

/** Who may have a statement read, what is accepted, and when a read counts against the weekly quota. */
class StatementControllerTest {
    private val reads = mutableListOf<StatementPage>()
    private var classified = 0
    private var mapped = 0
    private var reply =
        """{"issuer":"Example Bank","cards":[{"cardNumber":"1234",
           "lines":[{"date":"02 JAN","description":"SHOP","amount":"1.00"}]}]}"""
    private var modelFailure: RuntimeException? = null
    private val quota =
        object : TurnQuota {
            var left = 1
            val spent = mutableListOf<String>()

            override fun allows(ownerId: String) = left > 0

            override fun spend(ownerId: String) {
                spent += ownerId
            }

            override fun disabled(ownerId: String) = false
        }
    private val owner = mock<ConversationOwner> { on { id() } doReturn OWNER }
    private val authorizer = AgentScopeAuthorizer()
    private val controller =
        StatementController(
            StatementReads { instruction, document ->
                if (instruction == UnbilledCsvReader.INSTRUCTION) {
                    mapped++
                    """{"date":0,"description":1,"type":2,"status":3,"debit":4,"credit":5}"""
                } else if (instruction == StatementClassifier.INSTRUCTION) {
                    classified++
                    """{"merchants":[{"key":"CORNER CAFE","merchant":"Corner Cafe","category":"Food"}]}"""
                } else {
                    reads += document
                    modelFailure?.let { throw it }
                    reply
                }
            },
            ReadGate(authorizer, TurnMetering(authorizer, owner, quota), quota, owner)
        )

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticateAs(vararg authorities: String) {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("test-user", "n/a", authorities.map(::SimpleGrantedAuthority))
    }

    private fun upload(bytes: ByteArray = PDF) = MockMultipartFile("file", "statement", "application/pdf", bytes)

    private val food = listOf(SpendCategory("Food"))

    private fun refusal(action: () -> Unit): HttpStatus {
        var status: HttpStatus? = null
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException::class.java) {
            status = HttpStatus.valueOf(it.statusCode.value())
        }
        return checkNotNull(status)
    }

    @Test
    fun `should read a metered caller's statement and count one turn`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)

        val proposal = controller.read(file = upload())

        assertThat(proposal.issuer).isEqualTo("Example Bank")
        assertThat(proposal.cards.single().lastFour).isEqualTo("1234")
        assertThat((reads.single() as StatementPage.Text).text)
            .contains("XXXX1234")
            .doesNotContain("JOHN", "SAMPLE STREET", "4111")
        assertThat(quota.spent).containsExactly(OWNER)
    }

    @Test
    fun `should send an image only once the caller consents to it going whole`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)

        assertThatThrownBy { controller.read(file = upload(PNG)) }
            .isInstanceOfSatisfying(ReadRefusal::class.java) {
                assertThat(it.statusCode.value()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT.value())
                assertThat(it.code).isEqualTo(StatementController.IMAGE_CONSENT)
            }
        assertThat(reads).isEmpty()
        assertThat(quota.spent).isEmpty()

        controller.read(file = upload(PNG), consent = true)

        assertThat(reads.single()).isInstanceOf(StatementPage.Image::class.java)
        assertThat(quota.spent).containsExactly(OWNER)
    }

    @Test
    fun `should put the lines in the caller's categories within the one turn`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)
        reply =
            """{"cards":[{"lines":[{"date":"02 JAN","description":"CORNER CAFE","amount":"4.50"}]}]}"""

        val line =
            controller
                .read(file = upload(), categories = food)
                .cards
                .single()
                .lines
                .single()

        assertThat(line.merchant).isEqualTo("Corner Cafe")
        assertThat(line.category).isEqualTo("Food")
        assertThat(classified).isEqualTo(1)
        assertThat(quota.spent).containsExactly(OWNER)
    }

    @Test
    fun `should read a card's unbilled transactions, asking the model only which column is which`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)
        val proposal = controller.read(file = upload(UNBILLED), categories = food)

        assertThat(proposal.unbilled).isTrue()
        assertThat(
            proposal.cards
                .single()
                .lines
                .single()
                .category
        ).isEqualTo("Food")
        assertThat(mapped).isEqualTo(1)
        assertThat(reads).isEmpty()
        assertThat(classified).isEqualTo(1)
    }

    @Test
    fun `should refuse a card's unbilled transactions as a bank statement`() {
        assertThatThrownBy {
            StatementDocument.of(UNBILLED, kind = StatementKind.BANK)
        }.isInstanceOf(UnreadableStatementException::class.java)
    }

    @Test
    fun `should refuse a caller without an agent scope, or out of turns, before reading anything`() {
        authenticateAs(AuthConstants.SCOPE_USER)
        assertThatThrownBy { controller.read(file = upload()) }.isInstanceOf(AccessDeniedException::class.java)

        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)
        quota.left = 0
        assertThat(refusal { controller.read(file = upload()) }).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)

        assertThat(reads).isEmpty()
    }

    @Test
    fun `should refuse a file that is empty, too large or neither a PDF nor an image`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)

        assertThat(refusal { controller.read(file = upload(ByteArray(0))) }).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(refusal { controller.read(file = upload("PK\u0003\u0004".toByteArray())) })
            .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
        assertThat(refusal { controller.read(file = upload(ByteArray(ReadGate.MAX_BYTES + 1))) })
            .isEqualTo(HttpStatus.CONTENT_TOO_LARGE)
        assertThat(reads).isEmpty()
    }

    @Test
    fun `should not count a statement that could not be read or was not answered`() {
        authenticateAs(AuthConstants.SCOPE_PREVIEW, AuthConstants.SCOPE_VERIFIED)

        assertThat(refusal { controller.read(file = upload("%PDF-1.7 broken".toByteArray())) })
            .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)

        reply = "no idea"
        assertThat(refusal { controller.read(file = upload()) }).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)

        modelFailure = VisionUnavailableException("down")
        assertThat(refusal { controller.read(file = upload()) }).isEqualTo(HttpStatus.BAD_GATEWAY)

        assertThat(quota.spent).isEmpty()
    }
}