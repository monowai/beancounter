package com.beancounter.marketdata.payslip

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PositionMoveRequest
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnStatusUpdateRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.SGD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.enrichment.DefaultEnricher
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.trn.SettleTransactionsRequest
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.TrnService
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultMatcher
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A scheduled payslip waits as PROPOSED until its owner accepts it, through MockMvc against the
 * H2 test database: history shows the status, settle moves every leg to SETTLED with the cash
 * the settlement service moves, delete still resyncs the schedule, and the proposed count can
 * leave payslip legs out. Each test registers its own users.
 */
@SpringMvcDbTest
class PayslipSettleTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var figiProxy: FigiProxy

    @MockitoBean
    private lateinit var fxTransactions: FxTransactions

    @MockitoBean
    private lateinit var cacheInvalidationProducer: CacheInvalidationProducer

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var enrichmentFactory: EnrichmentFactory

    @Autowired
    private lateinit var defaultEnricher: DefaultEnricher

    @Autowired
    private lateinit var recurringPayslipRepository: RecurringPayslipRepository

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    @Autowired
    private lateinit var trnService: TrnService

    @Autowired
    private lateinit var payslipRecorder: PayslipRecorder

    @Autowired
    private lateinit var dateUtils: DateUtils

    /** A pay date already due, so its legs show in the proposed review and can settle. */
    private val paid: LocalDate get() = dateUtils.date.minusMonths(1)

    @BeforeEach
    fun configure() {
        enrichmentFactory.register(defaultEnricher)
    }

    /** A registered user with an SGD portfolio, optionally funded from another, and a bank account. */
    private inner class Payee(
        val name: String,
        fundedFrom: (BcMvcHelper) -> String? = { null }
    ) {
        val helper = BcMvcHelper(mockMvc, mockAuthConfig.getUserToken(SystemUser(name, "$name@testing.com")))
        val token: Jwt = helper.token

        init {
            helper.registerUser()
        }

        val funding: String? = fundedFrom(helper)
        val portfolio: Portfolio =
            helper.portfolio(
                PortfolioInput(name.uppercase(), name, currency = SGD.code, cashPortfolioId = funding)
            )
        val cash: Asset =
            helper.asset(AssetRequest(AssetInput.toAccount(SGD, "$name-BANK", "$name bank", owner = "")))

        fun schedule(nextPayDate: LocalDate): RecurringPayslip =
            recurringPayslipRepository.save(
                RecurringPayslip(
                    ownerId = portfolio.owner.id,
                    portfolioId = portfolio.id,
                    cashAssetId = cash.id,
                    grossSalary = BigDecimal("10000"),
                    tax = BigDecimal("500"),
                    dayOfMonth = nextPayDate.dayOfMonth,
                    nextPayDate = nextPayDate
                )
            )

        /** A cash leg as svc-retire sends it: SETTLED. */
        fun leg(
            callerRef: CallerRef,
            trnType: TrnType,
            amount: String,
            cashAmount: String,
            tradeDate: LocalDate,
            status: TrnStatus = TrnStatus.SETTLED
        ) = TrnInput(
            callerRef = callerRef,
            assetId = cash.id,
            cashAssetId = cash.id,
            trnType = trnType,
            quantity = BigDecimal(amount),
            price = BigDecimal.ONE,
            tradeCurrency = SGD.code,
            cashCurrency = SGD.code,
            tradeAmount = BigDecimal(amount),
            cashAmount = BigDecimal(cashAmount),
            tradeDate = tradeDate,
            tax = if (trnType == TrnType.DEDUCTION) BigDecimal(amount) else BigDecimal.ZERO,
            status = status
        )

        /**
         * The history item of a payslip the schedule recorded for [payDate]: salary and tax legs,
         * and a CPF credit when [cpfAssetId] is given.
         */
        fun scheduled(
            payDate: LocalDate = paid,
            cpfAssetId: String? = null
        ): JsonNode {
            val row = schedule(payDate)

            fun ref(leg: Int) = CallerRef(PayslipLegs.PROVIDER, row.id, PayslipLegs.callerId(payDate, leg))
            payslipRecorder.record(
                PayslipTrns(
                    recurringPayslipId = row.id,
                    portfolioId = portfolio.id,
                    payDate = payDate,
                    trns =
                        listOf(
                            leg(ref(PayslipLegs.SALARY), TrnType.DEPOSIT, "10000", "10000", payDate),
                            leg(ref(PayslipLegs.TAX), TrnType.DEDUCTION, "500", "-500", payDate)
                        ) +
                            listOfNotNull(
                                cpfAssetId?.let {
                                    leg(ref(PayslipLegs.CPF_CREDIT), TrnType.ADD, "1700", "0", payDate)
                                        .copy(assetId = it, cashAssetId = null, tax = BigDecimal.ZERO)
                                }
                            )
                )
            )
            return list(this).single { it.path("batch").asString() == row.id }
        }

        fun legs(
            status: TrnStatus,
            portfolioId: String = portfolio.id
        ): List<Trn> =
            trnRepository
                .findByPortfolioId(portfolioId, LocalDate.of(2100, 1, 1), status)
                .filter { it.callerRef?.provider == PayslipLegs.PROVIDER }

        fun proposedIds(): List<String> =
            call(get("/trns/proposed"), token)
                .path("data")
                .path("trns")
                .toList()
                .map { it.path("id").asString() }

        fun proposedCount(query: String = ""): Long =
            call(get("/trns/proposed/count$query"), token).path("count").asLong()

        fun nextPayDate(): LocalDate =
            LocalDate.parse(call(get("$ROOT/recurring"), token).path("data").path("nextPayDate").asString())
    }

    private fun call(
        request: MockHttpServletRequestBuilder,
        token: Jwt,
        expect: ResultMatcher = status().isOk,
        body: Any? = null
    ): JsonNode {
        val builder = request.with(jwt().jwt(token)).with(csrf())
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(body))
        }
        val content =
            mockMvc
                .perform(builder)
                .andExpect(expect)
                .andReturn()
                .response.contentAsString
        return objectMapper.readTree(content.ifBlank { "{}" })
    }

    private fun list(payee: Payee): List<JsonNode> = call(get(ROOT), payee.token).path("data").toList()

    private fun path(payslip: JsonNode) =
        "$ROOT/${payslip.path("batch").asString()}/${payslip.path("payDate").asString()}"

    private fun settle(
        payee: Payee,
        payslip: JsonNode,
        expect: ResultMatcher = status().isOk
    ): JsonNode = call(post("${path(payslip)}/settle"), payee.token, expect)

    /** A payee whose portfolio is funded from a master portfolio of their own. */
    private fun funded(name: String): Pair<Payee, Portfolio> {
        lateinit var master: Portfolio
        val payee =
            Payee(name) { helper ->
                master =
                    helper.portfolio(PortfolioInput("${name.uppercase()}-MASTER", "$name master", currency = SGD.code))
                master.id
            }
        return payee to master
    }

    /**
     * Every auto-settle leg under the salary leg's caller id for [payDate], whoever owns it.
     * The tests share one database, so each test that reads this pays on a date of its own.
     */
    private fun sweep(payDate: LocalDate): List<Trn> =
        trnRepository.findByCallerRefProviderAndCallerRefBatch(
            CallerRef.AUTO_SETTLE,
            PayslipLegs.callerId(payDate, PayslipLegs.SALARY)
        )

    /**
     * The settled pair auto-settle emitted for a salary leg recorded as INCOME, before salary
     * became a deposit: out of the payee's portfolio, into [master]. Returns the leg ids.
     */
    private fun swept(
        payee: Payee,
        master: Portfolio,
        payDate: LocalDate
    ): List<String> {
        fun leg(
            type: TrnType,
            portfolio: Portfolio,
            cashAmount: String
        ) = trnService.save(
            portfolio,
            TrnRequest(
                portfolio.id,
                listOf(
                    payee.leg(
                        CallerRef(
                            CallerRef.AUTO_SETTLE,
                            PayslipLegs.callerId(payDate, PayslipLegs.SALARY),
                            "${portfolio.id}-$type"
                        ),
                        type,
                        "10000",
                        cashAmount,
                        payDate
                    )
                )
            )
        )
        return (
            leg(
                TrnType.WITHDRAWAL,
                payee.portfolio,
                "-10000"
            ) + leg(TrnType.DEPOSIT, master, "10000")
        ).map { it.id }
    }

    /** Settled cash in a portfolio: the sum of its settled transactions' signed cash amounts. */
    private fun cashIn(portfolioId: String): BigDecimal =
        trnRepository
            .findByPortfolioId(portfolioId, dateUtils.date, TrnStatus.SETTLED)
            .fold(BigDecimal.ZERO) { total, trn -> total + trn.cashAmount }

    @Test
    fun `should show a scheduled payslip as proposed and a manual one as settled in history`() {
        val payee = Payee("pst-history")
        val scheduled = payee.scheduled()
        call(
            post(ROOT),
            payee.token,
            body =
                mapOf(
                    "portfolioId" to payee.portfolio.id,
                    "cashAssetId" to payee.cash.id,
                    "tradeDate" to paid.minusMonths(1).toString(),
                    "grossSalary" to BigDecimal("9000")
                )
        )

        assertThat(scheduled.path("status").asString()).isEqualTo("PROPOSED")
        assertThat(list(payee).associate { it.path("batch").asString() to it.path("status").asString() })
            .containsEntry(scheduled.path("batch").asString(), "PROPOSED")
            .containsValue("SETTLED")
            .hasSize(2)
        assertThat(call(get(path(scheduled)), payee.token).path("data").path("status").asString())
            .isEqualTo("PROPOSED")
    }

    @Test
    fun `should settle every leg of a proposed payslip and drop it from the proposed review`() {
        val payee = Payee("pst-settle")
        val scheduled = payee.scheduled()
        val legIds = scheduled.path("trnIds").toList().map { it.asString() }
        assertThat(legIds).hasSize(2)
        assertThat(payee.proposedIds()).containsAll(legIds)

        val settled = settle(payee, scheduled).path("data")

        assertThat(settled.path("status").asString()).isEqualTo("SETTLED")
        assertThat(settled.path("batch").asString()).isEqualTo(scheduled.path("batch").asString())
        assertThat(settled.path("payDate").asString()).isEqualTo(paid.toString())
        assertThat(settled.path("netPay").decimalValue()).isEqualByComparingTo("9500")
        assertThat(settled.path("trnIds").toList().map { it.asString() }).containsExactlyInAnyOrderElementsOf(legIds)
        assertThat(payee.legs(TrnStatus.SETTLED).map { it.id }).containsExactlyInAnyOrderElementsOf(legIds)
        assertThat(payee.legs(TrnStatus.PROPOSED)).isEmpty()
        assertThat(payee.proposedIds()).doesNotContainAnyElementsOf(legIds)
        assertThat(list(payee).single().path("status").asString()).isEqualTo("SETTLED")
    }

    @Test
    fun `should settle the legs in both portfolios when a position move has split the payslip`() {
        val payee = Payee("pst-split")
        val cpf =
            payee.helper.asset(AssetRequest(AssetInput.toPolicy(SGD, "pst-split-CPF", "pst-split CPF", owner = "")))
        val elsewhere = payee.helper.portfolio(PortfolioInput("PST-SPLIT-2", "pst-split 2", currency = SGD.code))
        val scheduled = payee.scheduled(cpfAssetId = cpf.id)
        call(
            post("/trns/move"),
            payee.token,
            body =
                PositionMoveRequest(
                    sourcePortfolioId = payee.portfolio.id,
                    targetPortfolioId = elsewhere.id,
                    assetId = cpf.id
                )
        )
        assertThat(payee.legs(TrnStatus.PROPOSED)).hasSize(2)
        assertThat(payee.legs(TrnStatus.PROPOSED, elsewhere.id).map { it.trnType }).containsExactly(TrnType.ADD)

        val settled = settle(payee, scheduled).path("data")

        assertThat(settled.path("status").asString()).isEqualTo("SETTLED")
        assertThat(settled.path("trnIds").size()).isEqualTo(3)
        assertThat(payee.legs(TrnStatus.SETTLED)).hasSize(2)
        assertThat(payee.legs(TrnStatus.SETTLED, elsewhere.id).map { it.trnType }).containsExactly(TrnType.ADD)
        assertThat(payee.legs(TrnStatus.PROPOSED)).isEmpty()
        assertThat(payee.legs(TrnStatus.PROPOSED, elsewhere.id)).isEmpty()
        assertThat(list(payee).single().path("status").asString()).isEqualTo("SETTLED")
    }

    @Test
    fun `should answer the same settled payslip when it is settled again`() {
        val payee = Payee("pst-twice")
        val scheduled = payee.scheduled()
        val first = settle(payee, scheduled)

        val second = settle(payee, scheduled)

        assertThat(second).isEqualTo(first)
        assertThat(second.path("data").path("status").asString()).isEqualTo("SETTLED")
        assertThat(payee.legs(TrnStatus.SETTLED)).hasSize(2)
    }

    @Test
    fun `should refuse to settle another owner's payslip and leave its legs proposed`() {
        val owner = Payee("pst-owner")
        val other = Payee("pst-other")
        val scheduled = owner.scheduled()

        settle(other, scheduled, status().isNotFound)

        assertThat(owner.legs(TrnStatus.PROPOSED)).hasSize(2)
        assertThat(owner.legs(TrnStatus.SETTLED)).isEmpty()
    }

    // Nothing is left to settle, so only the payslip's own access check stands in the way.
    @Test
    fun `should not show another owner's settled payslip to a caller who settles it again`() {
        val owner = Payee("pst-settled-owner")
        val other = Payee("pst-settled-other")
        val scheduled = owner.scheduled()
        settle(owner, scheduled)

        val refused = settle(other, scheduled, status().isNotFound)

        assertThat(refused.has("data")).isFalse()
    }

    @Test
    fun `should refuse to settle a payslip dated in the future and leave every leg proposed`() {
        val payee = Payee("pst-future")
        val scheduled = payee.scheduled(dateUtils.date.plusDays(3))

        settle(payee, scheduled, status().isBadRequest)

        assertThat(payee.legs(TrnStatus.PROPOSED)).hasSize(2)
        assertThat(payee.legs(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should leave every leg proposed when one leg cannot settle after the others have`() {
        val payee = Payee("pst-partial")
        val cpf =
            payee.helper.asset(AssetRequest(AssetInput.toPolicy(SGD, "pst-partial-CPF", "pst-partial CPF", owner = "")))
        val scheduled = payee.scheduled(cpfAssetId = cpf.id)
        whenever(fxTransactions.setRates(any<Portfolio>(), argThat<Trn> { asset.id == cpf.id }))
            .thenThrow(IllegalStateException("no rate"))

        settle(payee, scheduled, status().isBadRequest)

        assertThat(payee.legs(TrnStatus.PROPOSED)).hasSize(3)
        assertThat(payee.legs(TrnStatus.SETTLED)).isEmpty()
        assertThat(list(payee).single().path("status").asString()).isEqualTo("PROPOSED")
    }

    @Test
    fun `should answer not found when there is no such payslip to settle`() {
        val payee = Payee("pst-unknown")

        call(post("$ROOT/no-such-batch/$paid/settle"), payee.token, status().isNotFound)
    }

    @Test
    fun `should keep the salary in the payslip's portfolio and send nothing to the funding portfolio`() {
        val (payee, master) = funded("pst-cash")
        val payDate = paid.minusDays(1)
        val scheduled = payee.scheduled(payDate)
        assertThat(sweep(payDate)).isEmpty()
        assertThat(cashIn(master.id)).isEqualByComparingTo("0")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("0")

        settle(payee, scheduled)

        // A payslip names its portfolio and account: the salary less the tax stays there.
        assertThat(sweep(payDate)).isEmpty()
        assertThat(cashIn(master.id)).isEqualByComparingTo("0")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("9500")
    }

    @Test
    fun `should take a swept salary back from the funding portfolio when its payslip is deleted`() {
        val (payee, master) = funded("pst-swept-delete")
        val (other, otherMaster) = funded("pst-swept-other")
        val payDate = paid.minusDays(2)
        val scheduled = payee.scheduled(payDate)
        settle(payee, scheduled)
        settle(other, other.scheduled(payDate))
        val swept = swept(payee, master, payDate)
        val otherSwept = swept(other, otherMaster, payDate)
        assertThat(cashIn(master.id)).isEqualByComparingTo("10000")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("-500")
        clearInvocations(cacheInvalidationProducer)

        call(delete(path(scheduled)), payee.token)

        assertThat(sweep(payDate).map { it.id })
            .doesNotContainAnyElementsOf(swept)
            .containsExactlyInAnyOrderElementsOf(otherSwept)
        assertThat(cashIn(master.id)).isEqualByComparingTo("0")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("0")
        assertThat(cashIn(otherMaster.id)).isEqualByComparingTo("10000")
        verify(cacheInvalidationProducer).sendTransactionEvent(master.id, payDate)
    }

    @Test
    fun `should take a swept salary back from the funding portfolio when its payslip is amended`() {
        val (payee, master) = funded("pst-swept-amend")
        val payDate = paid.minusDays(3)
        val scheduled = payee.scheduled(payDate)
        settle(payee, scheduled)
        swept(payee, master, payDate)
        clearInvocations(cacheInvalidationProducer)

        call(
            put(path(scheduled)),
            payee.token,
            body =
                mapOf(
                    "portfolioId" to payee.portfolio.id,
                    "cashAssetId" to payee.cash.id,
                    "tradeDate" to payDate.toString(),
                    "grossSalary" to BigDecimal("12000"),
                    "tax" to BigDecimal("800")
                )
        )

        assertThat(sweep(payDate)).isEmpty()
        assertThat(cashIn(master.id)).isEqualByComparingTo("0")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("11200")
        verify(cacheInvalidationProducer).sendTransactionEvent(master.id, payDate)
    }

    @Test
    fun `should pass on the doubt about whose a salary's cash legs are`() {
        val (payee, master) = funded("pst-doubt")
        val payDate = paid.minusDays(9)
        val scheduled = payee.scheduled(payDate)
        val salary = payee.legs(TrnStatus.PROPOSED).single { it.trnType == TrnType.DEPOSIT }
        trnRepository.save(salary.copy(trnType = TrnType.INCOME))
        // Half a pair, with a reference that two owners' salaries have: whose it is, is a guess.
        Payee("pst-doubt-other").scheduled(payDate)
        trnRepository.deleteById(swept(payee, master, payDate).first())

        assertThat(warnings(settle(payee, scheduled))).singleElement().asString().contains(salary.id)

        val again =
            mapOf(
                "portfolioId" to payee.portfolio.id,
                "cashAssetId" to payee.cash.id,
                "tradeDate" to payDate.toString(),
                "grossSalary" to BigDecimal("12000"),
                "tax" to BigDecimal("800")
            )
        val amended = call(put(path(scheduled)), payee.token, body = again)
        assertThat(warnings(amended)).singleElement().asString().contains(salary.id)
    }

    private fun warnings(response: JsonNode) = response.path("warnings").toList().map { it.asString() }

    @Test
    fun `should take a swept salary back from the funding portfolio when its salary is unsettled`() {
        val (payee, master) = funded("pst-swept-unsettle")
        val payDate = paid.minusDays(4)
        val scheduled = payee.scheduled(payDate)
        settle(payee, scheduled)
        val swept = swept(payee, master, payDate)
        val salary = payee.legs(TrnStatus.SETTLED).single { it.trnType == TrnType.DEPOSIT }
        clearInvocations(cacheInvalidationProducer)

        val unsettled =
            call(
                patch("/trns/${salary.id}/status"),
                payee.token,
                body = TrnStatusUpdateRequest(TrnStatus.PROPOSED)
            )

        assertThat(unsettled.path("siblings").toList().map { it.asString() }).containsExactlyInAnyOrderElementsOf(swept)
        assertThat(sweep(payDate)).isEmpty()
        assertThat(cashIn(master.id)).isEqualByComparingTo("0")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("-500")
        verify(cacheInvalidationProducer).sendTransactionEvent(master.id, payDate)

        settle(payee, scheduled)

        assertThat(sweep(payDate)).isEmpty()
        assertThat(cashIn(master.id)).isEqualByComparingTo("0")
        assertThat(cashIn(payee.portfolio.id)).isEqualByComparingTo("9500")
    }

    /**
     * A settled payslip with a swept salary, and a user holding a share of [accessLevel] on the
     * payslip's portfolio and none on the funding portfolio.
     */
    private inner class Shared(
        name: String,
        val payDate: LocalDate,
        accessLevel: ShareAccessLevel = ShareAccessLevel.VIEW,
        linked: Boolean = false
    ) {
        private val funded = funded(name)
        val payee: Payee = funded.first
        val fundingCode = funded.second.code
        val viewer = Payee("$name-viewer")
        val payslip: JsonNode = payee.scheduled(payDate).also { settle(payee, it) }
        val swept: List<String> = swept(payee, funded.second, payDate)
        val salary: Trn get() = payee.legs(TrnStatus.SETTLED).single { it.trnType == TrnType.DEPOSIT }

        init {
            if (linked) sweep(payDate).forEach { trnRepository.save(it.apply { settlesTrnId = salary.id }) }
            portfolioShareRepository.save(
                PortfolioShare(
                    portfolio = payee.portfolio,
                    sharedWith = viewer.portfolio.owner,
                    accessLevel = accessLevel,
                    status = ShareStatus.ACTIVE,
                    createdBy = payee.portfolio.owner
                )
            )
            // The share is real: the viewer reads the portfolio.
            call(get("/portfolios/${payee.portfolio.id}"), viewer.token)
        }

        fun assertUntouched() {
            assertThat(payee.legs(TrnStatus.SETTLED)).hasSize(2)
            assertThat(payee.legs(TrnStatus.PROPOSED)).isEmpty()
            val sweep = sweep(payDate)
            assertThat(sweep.map { it.id }).containsExactlyInAnyOrderElementsOf(swept)
            assertThat(sweep.map { it.status }).containsOnly(TrnStatus.SETTLED)
        }
    }

    @Test
    fun `should refuse a read-only viewer who unsettles a swept salary and leave it and its sweep settled`() {
        val shared = Shared("pst-view-unsettle", paid.minusDays(5))

        call(
            patch("/trns/${shared.salary.id}/status"),
            shared.viewer.token,
            status().isForbidden,
            TrnStatusUpdateRequest(TrnStatus.PROPOSED)
        )
        shared.assertUntouched()

        call(
            post("/trns/portfolio/${shared.payee.portfolio.id}/unsettle"),
            shared.viewer.token,
            status().isForbidden,
            SettleTransactionsRequest(listOf(shared.salary.id))
        )
        shared.assertUntouched()
    }

    @Test
    fun `should refuse a read-only viewer who amends or deletes a swept payslip and leave its sweep settled`() {
        val shared = Shared("pst-view-amend", paid.minusDays(6))

        call(
            put(path(shared.payslip)),
            shared.viewer.token,
            status().isNotFound,
            mapOf(
                "portfolioId" to shared.payee.portfolio.id,
                "cashAssetId" to shared.payee.cash.id,
                "tradeDate" to shared.payDate.toString(),
                "grossSalary" to BigDecimal("1")
            )
        )
        shared.assertUntouched()

        call(delete(path(shared.payslip)), shared.viewer.token, status().isNotFound)
        shared.assertUntouched()
    }

    @Test
    fun `should refuse a sharer who cannot write the funding portfolio and leave the swept salary settled`() {
        val shared = Shared("pst-full-share", paid.minusDays(7), ShareAccessLevel.FULL)

        call(
            patch("/trns/${shared.salary.id}/status"),
            shared.viewer.token,
            status().isForbidden,
            TrnStatusUpdateRequest(TrnStatus.PROPOSED)
        )
        shared.assertUntouched()

        call(delete(path(shared.payslip)), shared.viewer.token, status().isNotFound)
        shared.assertUntouched()
    }

    @Test
    fun `should leave a swept salary settled for the same sharer when its cash legs name it`() {
        val shared = Shared("pst-full-linked", paid.minusDays(12), ShareAccessLevel.FULL, linked = true)

        call(
            patch("/trns/${shared.salary.id}/status"),
            shared.viewer.token,
            status().isForbidden,
            TrnStatusUpdateRequest(TrnStatus.PROPOSED)
        )
        shared.assertUntouched()

        call(
            post("/trns/portfolio/${shared.payee.portfolio.id}/unsettle"),
            shared.viewer.token,
            status().isForbidden,
            SettleTransactionsRequest(listOf(shared.salary.id))
        )
        shared.assertUntouched()
    }

    @Test
    fun `should keep a payslip to its owner whatever share another user has on the portfolio`() {
        val shared = Shared("pst-owner-only", paid.minusDays(8), ShareAccessLevel.FULL)
        val payslip = path(shared.payslip)
        val body =
            mapOf(
                "portfolioId" to shared.payee.portfolio.id,
                "cashAssetId" to shared.payee.cash.id,
                "tradeDate" to shared.payDate.toString(),
                "grossSalary" to BigDecimal("1")
            )

        call(get(payslip), shared.viewer.token, status().isNotFound)
        call(put(payslip), shared.viewer.token, status().isNotFound, body)
        settle(shared.viewer, shared.payslip, status().isNotFound)
        call(post("/payslips"), shared.viewer.token, status().isNotFound, body + ("tradeDate" to "2020-01-15"))
        assertThat(call(get("/payslips"), shared.viewer.token).path("data")).isEmpty()

        shared.assertUntouched()
        assertThat(call(get(payslip), shared.payee.token).path("data").path("status").asString()).isEqualTo("SETTLED")
    }

    @Test
    fun `should keep a proposed payslip out of the earmarked cash feed`() {
        val payee = Payee("pst-earmark")
        payee.scheduled()
        trnService.save(
            payee.portfolio,
            TrnRequest(
                payee.portfolio.id,
                listOf(
                    payee.leg(
                        CallerRef("TEST", "pst-earmark", "deposit"),
                        TrnType.DEPOSIT,
                        "100",
                        "100",
                        paid,
                        TrnStatus.PROPOSED
                    )
                )
            )
        )
        assertThat(payee.legs(TrnStatus.PROPOSED).map { it.trnType }).contains(TrnType.DEPOSIT)
        val plainDeposit = payee.proposedIds() - payee.legs(TrnStatus.PROPOSED).map { it.id }.toSet()
        assertThat(plainDeposit).hasSize(1)

        val earmarked =
            call(get("/trns/portfolio/${payee.portfolio.id}/proposed-cash"), payee.token)
                .path("data")
                .path("trns")
                .toList()
                .map { it.path("id").asString() }

        assertThat(earmarked).containsExactlyElementsOf(plainDeposit)
    }

    @Test
    fun `should delete a proposed payslip and bring the schedule back to its pay date`() {
        val payee = Payee("pst-delete")
        val payDate = dateUtils.date.plusDays(3)
        val scheduled = payee.scheduled(payDate)
        assertThat(scheduled.path("status").asString()).isEqualTo("PROPOSED")
        assertThat(payee.nextPayDate()).isEqualTo(PayDates.next(payDate, payDate.dayOfMonth))

        val deleted = call(delete(path(scheduled)), payee.token).path("data").toList().map { it.asString() }

        assertThat(deleted).containsExactlyInAnyOrderElementsOf(scheduled.path("trnIds").toList().map { it.asString() })
        assertThat(payee.legs(TrnStatus.PROPOSED)).isEmpty()
        assertThat(list(payee)).isEmpty()
        assertThat(payee.nextPayDate()).isEqualTo(payDate)
    }

    @Test
    fun `should leave payslip legs out of the proposed count only when asked to`() {
        val payee = Payee("pst-count")
        payee.scheduled()
        trnService.save(
            payee.portfolio,
            TrnRequest(
                payee.portfolio.id,
                listOf(
                    payee.leg(
                        CallerRef("TEST", "pst-count", "deposit"),
                        TrnType.DEPOSIT,
                        "100",
                        "100",
                        paid,
                        TrnStatus.PROPOSED
                    )
                )
            )
        )

        assertThat(payee.proposedCount()).isEqualTo(3)
        assertThat(payee.proposedCount("?excludeProvider=${PayslipLegs.PROVIDER}")).isEqualTo(1)
        assertThat(payee.proposedCount("?excludeProvider=TEST")).isEqualTo(2)
        assertThat(payee.proposedCount("?excludeProvider=")).isEqualTo(3)
        assertThat(payee.proposedCount("?excludeProvider=%20")).isEqualTo(3)
        assertThat(payee.proposedCount("?excludeProvider=${PayslipLegs.PROVIDER}&scope=MANAGED")).isEqualTo(0)
    }

    @Test
    fun `should reject an excluded provider longer than the provider column`() {
        val payee = Payee("pst-count-long")

        call(get("/trns/proposed/count?excludeProvider=${"x".repeat(255)}"), payee.token)
        call(get("/trns/proposed/count?excludeProvider=${"x".repeat(256)}"), payee.token, status().isBadRequest)
    }

    companion object {
        private const val ROOT = "/payslips"
    }
}