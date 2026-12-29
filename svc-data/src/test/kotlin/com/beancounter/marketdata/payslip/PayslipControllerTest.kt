package com.beancounter.marketdata.payslip

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.SGD
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.enrichment.DefaultEnricher
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.assets.privateasset.PolicyType
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfig
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfigRepository
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.TrnService
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.verify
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
 * Payslip history end to end through MockMvc against the H2 test database: create, list, amend
 * and delete a payslip as one unit, and the guard that refuses edits to a single leg. Each test
 * registers its own users. The portfolio is in USD and the cash account in SGD, so every leg
 * must carry the cash account's currency.
 */
@SpringMvcDbTest
class PayslipControllerTest {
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
    private lateinit var privateAssetConfigRepository: PrivateAssetConfigRepository

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var trnService: TrnService

    @Autowired
    private lateinit var dateUtils: DateUtils

    @BeforeEach
    fun configure() {
        enrichmentFactory.register(defaultEnricher)
    }

    /** A registered user with a USD portfolio, an SGD bank account and an SGD CPF policy. */
    private inner class Payee(
        val name: String
    ) {
        val helper = BcMvcHelper(mockMvc, mockAuthConfig.getUserToken(SystemUser(name, "$name@testing.com")))
        val token: Jwt = helper.token

        init {
            helper.registerUser()
        }

        val portfolio: Portfolio = helper.portfolio(PortfolioInput(name.uppercase(), name, currency = USD.code))
        val cash: Asset =
            helper.asset(AssetRequest(AssetInput.toAccount(SGD, "$name-BANK", "$name bank", owner = "")))
        val cpf: Asset =
            helper.asset(AssetRequest(AssetInput.toPolicy(SGD, "$name-CPF", "$name CPF", owner = ""))).also {
                privateAssetConfigRepository.save(PrivateAssetConfig(assetId = it.id, policyType = PolicyType.CPF))
            }

        fun second(): Portfolio =
            helper.portfolio(PortfolioInput("${name.uppercase()}-2", "$name 2", currency = USD.code))

        fun body(
            tradeDate: String = "2026-10-25",
            gross: String = "10000",
            tax: String = "500",
            employee: String = "2000",
            buckets: Map<String, String> = mapOf("OA" to "2300", "SA" to "600", "MA" to "800"),
            portfolioId: String = portfolio.id,
            cpfAssetId: String? = cpf.id,
            cpfSource: String? = null
        ): Map<String, Any?> =
            listOfNotNull(cpfSource?.let { "cpfSource" to it }).toMap() +
                mapOf(
                    "portfolioId" to portfolioId,
                    "cashAssetId" to cash.id,
                    "tradeDate" to tradeDate,
                    "grossSalary" to gross.toBigDecimal(),
                    "tax" to tax.toBigDecimal(),
                    "cpfAssetId" to cpfAssetId,
                    "employeeContribution" to employee.toBigDecimal(),
                    "buckets" to buckets.mapValues { it.value.toBigDecimal() }
                )

        fun trns(portfolioId: String = portfolio.id): List<Trn> =
            trnRepository.findByPortfolioId(portfolioId, LocalDate.of(2100, 1, 1), TrnStatus.SETTLED).toList()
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

    private fun create(
        payee: Payee,
        body: Map<String, Any?> = payee.body()
    ): JsonNode = call(post(ROOT), payee.token, body = body).path("data")

    private fun list(payee: Payee): List<JsonNode> = call(get(ROOT), payee.token).path("data").toList()

    private fun path(payslip: JsonNode) =
        "$ROOT/${payslip.path("batch").asString()}/${payslip.path("payDate").asString()}"

    @Test
    fun `should create a payslip whose legs carry the cash currency and list it with derived totals`() {
        val payee = Payee("ps-create")

        val created = create(payee)

        assertThat(created.path("batch").asString()).isNotBlank()
        assertThat(created.path("payDate").asString()).isEqualTo("2026-10-25")
        assertThat(created.path("trnIds").size()).isEqualTo(4)
        val legs = payee.trns()
        assertThat(legs).hasSize(4)
        assertThat(legs.map { it.callerRef?.provider }.toSet()).containsExactly("PAYSLIP")
        assertThat(legs.map { it.callerRef?.batch }.toSet()).containsExactly(created.path("batch").asString())
        assertThat(legs.map { it.callerRef?.callerId })
            .containsExactlyInAnyOrder("2026-10-25-1", "2026-10-25-2", "2026-10-25-3", "2026-10-25-4")
        assertThat(legs.map { it.tradeCurrency.code }.toSet()).containsExactly(SGD.code)
        val cashLegs = legs.filter { it.trnType != TrnType.ADD }
        assertThat(cashLegs.map { it.cashCurrency?.code }.toSet()).containsExactly(SGD.code)
        assertThat(cashLegs.map { it.cashAmount })
            .usingElementComparator(BigDecimal::compareTo)
            .containsExactlyInAnyOrder(BigDecimal("10000"), BigDecimal("-2000"), BigDecimal("-500"))
        // The salary is a deposit into the account the payslip names, in the fields any cash
        // deposit carries: the amount in quantity at price 1, settling to the account itself.
        val salary = legs.single { it.callerRef?.callerId == "2026-10-25-1" }
        assertThat(salary.trnType).isEqualTo(TrnType.DEPOSIT)
        assertThat(salary.asset.id).isEqualTo(payee.cash.id)
        assertThat(salary.cashAsset?.id).isEqualTo(payee.cash.id)
        assertThat(salary.quantity).isEqualByComparingTo("10000")
        assertThat(salary.price).isEqualByComparingTo("1")
        assertThat(salary.tradeAmount).isEqualByComparingTo("10000")
        assertThat(salary.cashAmount).isEqualByComparingTo("10000")
        assertThat(legs.map { it.trnType }).doesNotContain(TrnType.INCOME)

        val listed = list(payee).single()
        assertThat(listed.path("batch").asString()).isEqualTo(created.path("batch").asString())
        assertThat(listed.path("portfolioId").asString()).isEqualTo(payee.portfolio.id)
        assertThat(listed.path("portfolioCode").asString()).isEqualTo(payee.portfolio.code)
        assertThat(listed.path("tradeDate").asString()).isEqualTo("2026-10-25")
        assertThat(listed.path("cashAssetId").asString()).isEqualTo(payee.cash.id)
        assertThat(listed.path("cashAssetName").asString()).isEqualTo(payee.cash.name)
        assertThat(listed.path("currency").asString()).isEqualTo(SGD.code)
        assertThat(listed.path("grossSalary").decimalValue()).isEqualByComparingTo("10000")
        assertThat(listed.path("tax").decimalValue()).isEqualByComparingTo("500")
        assertThat(listed.path("employeeContribution").decimalValue()).isEqualByComparingTo("2000")
        assertThat(listed.path("netPay").decimalValue()).isEqualByComparingTo("7500")
        assertThat(listed.path("cpfAssetId").asString()).isEqualTo(payee.cpf.id)
        assertThat(listed.path("cpfContribution").decimalValue()).isEqualByComparingTo("3700")
        assertThat(listed.path("buckets").path("OA").decimalValue()).isEqualByComparingTo("2300")
        assertThat(listed.path("buckets").path("SA").decimalValue()).isEqualByComparingTo("600")
        assertThat(listed.path("buckets").path("MA").decimalValue()).isEqualByComparingTo("800")
        assertThat(listed.path("trnIds").toList().map { it.asString() })
            .containsExactlyInAnyOrderElementsOf(legs.map { it.id })

        val read = call(get(path(created)), payee.token).path("data")
        assertThat(read.path("netPay").decimalValue()).isEqualByComparingTo("7500")
    }

    @Test
    fun `should create a salary-only payslip without CPF or tax legs`() {
        val payee = Payee("ps-salary-only")

        val created = create(payee, payee.body(tax = "0", employee = "0", buckets = emptyMap(), cpfAssetId = null))

        assertThat(payee.trns().map { it.callerRef?.callerId }).containsExactly("2026-10-25-1")
        assertThat(created.path("netPay").decimalValue()).isEqualByComparingTo("10000")
        assertThat(created.path("cpfAssetId").isNull).isTrue()
        assertThat(created.path("cpfContribution").decimalValue()).isEqualByComparingTo("0")
        assertThat(created.path("cpfSource").asString()).isEqualTo("NONE")
    }

    @Test
    fun `should record the CPF as keyed when the request does not say how it was set`() {
        val payee = Payee("ps-cpf-keyed")

        val created = create(payee)

        assertThat(created.path("cpfSource").asString()).isEqualTo("KEYED")
        assertThat(list(payee).single().path("cpfSource").asString()).isEqualTo("KEYED")
    }

    @Test
    fun `should record the CPF as calculated only when the caller says so and keep it through an amend`() {
        val payee = Payee("ps-cpf-calculated")

        val created = create(payee, payee.body(cpfSource = "CALCULATED"))

        assertThat(created.path("cpfSource").asString()).isEqualTo("CALCULATED")
        assertThat(call(get(path(created)), payee.token).path("data").path("cpfSource").asString())
            .isEqualTo("CALCULATED")

        val keyed = call(put(path(created)), payee.token, body = payee.body(cpfSource = "KEYED")).path("data")
        assertThat(keyed.path("cpfSource").asString()).isEqualTo("KEYED")

        val withoutCpf =
            call(
                put(path(created)),
                payee.token,
                body = payee.body(employee = "0", buckets = emptyMap(), cpfAssetId = null, cpfSource = "CALCULATED")
            ).path("data")
        assertThat(withoutCpf.path("cpfSource").asString()).isEqualTo("NONE")
    }

    @Test
    fun `should read a payslip recorded before the CPF source was stored as keyed`() {
        val payee = Payee("ps-cpf-legacy")
        create(payee, payee.body(cpfSource = "CALCULATED"))
        trnRepository.saveAll(payee.trns().onEach { it.cpfSource = null })

        assertThat(list(payee).single().path("cpfSource").asString()).isEqualTo("KEYED")
    }

    @Test
    fun `should list newest trade date first`() {
        val payee = Payee("ps-order")
        create(payee, payee.body(tradeDate = "2026-08-25"))
        create(payee, payee.body(tradeDate = "2026-10-25"))
        create(payee, payee.body(tradeDate = "2026-09-25"))

        assertThat(list(payee).map { it.path("tradeDate").asString() })
            .containsExactly("2026-10-25", "2026-09-25", "2026-08-25")
    }

    @Test
    fun `should amend all legs atomically keeping the batch and pay date and invalidate from the earlier date`() {
        val payee = Payee("ps-amend")
        val created = create(payee)
        val oldIds = payee.trns().map { it.id }
        clearInvocations(cacheInvalidationProducer)

        val amended =
            call(
                put(path(created)),
                payee.token,
                body = payee.body(tradeDate = "2026-10-27", gross = "12000", tax = "800", employee = "0")
            ).path("data")

        assertThat(amended.path("batch").asString()).isEqualTo(created.path("batch").asString())
        assertThat(amended.path("payDate").asString()).isEqualTo("2026-10-25")
        assertThat(amended.path("tradeDate").asString()).isEqualTo("2026-10-27")
        val legs = payee.trns()
        assertThat(legs.map { it.id }).doesNotContainAnyElementsOf(oldIds)
        assertThat(legs.map { it.callerRef?.callerId })
            .containsExactlyInAnyOrder("2026-10-25-1", "2026-10-25-3", "2026-10-25-4")
        assertThat(legs.map { it.callerRef?.batch }.toSet()).containsExactly(created.path("batch").asString())
        assertThat(legs.map { it.tradeDate }.toSet()).containsExactly(LocalDate.of(2026, 10, 27))
        val listed = list(payee).single()
        assertThat(listed.path("grossSalary").decimalValue()).isEqualByComparingTo("12000")
        assertThat(listed.path("tax").decimalValue()).isEqualByComparingTo("800")
        assertThat(listed.path("employeeContribution").decimalValue()).isEqualByComparingTo("0")
        assertThat(listed.path("netPay").decimalValue()).isEqualByComparingTo("11200")
        verify(cacheInvalidationProducer).sendTransactionEvent(payee.portfolio.id, LocalDate.of(2026, 10, 25))
    }

    @Test
    fun `should move the payslip to another portfolio and invalidate the old one`() {
        val payee = Payee("ps-move")
        val target = payee.second()
        val created = create(payee)
        clearInvocations(cacheInvalidationProducer)

        call(put(path(created)), payee.token, body = payee.body(portfolioId = target.id, tradeDate = "2026-10-20"))

        assertThat(payee.trns()).isEmpty()
        assertThat(payee.trns(target.id)).hasSize(4)
        verify(cacheInvalidationProducer).sendTransactionEvent(payee.portfolio.id, LocalDate.of(2026, 10, 25))
        verify(cacheInvalidationProducer).sendTransactionEvent(target.id, LocalDate.of(2026, 10, 20))
    }

    @Test
    fun `should delete every leg of the payslip and invalidate its portfolio`() {
        val payee = Payee("ps-delete")
        val created = create(payee)
        val ids = payee.trns().map { it.id }
        clearInvocations(cacheInvalidationProducer)

        val deleted = call(delete(path(created)), payee.token).path("data").toList().map { it.asString() }

        assertThat(deleted).containsExactlyInAnyOrderElementsOf(ids)
        assertThat(payee.trns()).isEmpty()
        assertThat(list(payee)).isEmpty()
        call(get(path(created)), payee.token, status().isNotFound)
        verify(cacheInvalidationProducer).sendTransactionEvent(payee.portfolio.id, LocalDate.of(2026, 10, 25))
    }

    @Test
    fun `should refuse to patch or delete a single payslip leg or post a payslip leg directly`() {
        val payee = Payee("ps-guard")
        create(payee)
        val leg = payee.trns().first()
        val input =
            TrnInput(
                assetId = payee.cash.id,
                trnType = leg.trnType,
                quantity = BigDecimal.ONE,
                price = BigDecimal.ONE,
                tradeDate = leg.tradeDate,
                status = TrnStatus.SETTLED
            )

        call(patch("/trns/{p}/{t}", payee.portfolio.id, leg.id), payee.token, status().isBadRequest, input)
        call(delete("/trns/{t}", leg.id), payee.token, status().isBadRequest)
        call(
            post("/trns"),
            payee.token,
            status().isBadRequest,
            TrnRequest(payee.portfolio.id, listOf(input.copy(callerRef = CallerRef("PAYSLIP", "b", "2026-10-25-1"))))
        )

        assertThat(payee.trns()).hasSize(4)
        assertThat(payee.trns().single { it.id == leg.id }.quantity).isEqualByComparingTo(leg.quantity)
    }

    @Test
    fun `should hide another user's payslip and refuse to amend or delete it`() {
        val owner = Payee("ps-owner")
        val other = Payee("ps-other")
        val created = create(owner)

        assertThat(list(other)).isEmpty()
        call(get(path(created)), other.token, status().isNotFound)
        call(put(path(created)), other.token, status().isNotFound, other.body())
        call(delete(path(created)), other.token, status().isNotFound)
        call(post(ROOT), other.token, status().isNotFound, owner.body())

        assertThat(owner.trns()).hasSize(4)
    }

    @Test
    fun `should refuse a service token`() {
        val created = create(Payee("ps-service-owner"))
        val service = mockAuthConfig.tokenUtils.getSystemToken(SystemUser(id = "ps-service"))

        call(get(ROOT), service, status().isForbidden)
        call(get(path(created)), service, status().isForbidden)
        call(get("$ROOT/recurring"), service, status().isForbidden)
    }

    @Test
    fun `should reject bad amounts and a cash asset the caller cannot use`() {
        val payee = Payee("ps-invalid")
        val other = Payee("ps-invalid-other")

        call(post(ROOT), payee.token, status().isBadRequest, payee.body(gross = "0"))
        call(post(ROOT), payee.token, status().isBadRequest, payee.body(tax = "-1"))
        call(post(ROOT), payee.token, status().isBadRequest, payee.body(employee = "-1"))
        call(post(ROOT), payee.token, status().isBadRequest, payee.body() + ("cashAssetId" to other.cash.id))
        call(post(ROOT), payee.token, status().isBadRequest, payee.body() + ("cashAssetId" to "no-such-asset"))

        assertThat(payee.trns()).isEmpty()
    }

    @Test
    fun `should list recurring payslip legs and amend them under their recurring batch`() {
        val payee = Payee("ps-recurring")

        fun leg(
            number: Int,
            type: TrnType,
            amount: String,
            cashAmount: String
        ) = TrnInput(
            callerRef = CallerRef("PAYSLIP", "recurring-id", "2026-11-01-$number"),
            assetId = payee.cash.id,
            cashAssetId = payee.cash.id,
            trnType = type,
            quantity = BigDecimal(amount),
            price = BigDecimal.ONE,
            tradeCurrency = SGD.code,
            cashCurrency = SGD.code,
            tradeAmount = BigDecimal(amount),
            cashAmount = BigDecimal(cashAmount),
            tradeDate = LocalDate.of(2026, 11, 1),
            tax = if (number == 3) BigDecimal(amount) else BigDecimal.ZERO,
            status = TrnStatus.SETTLED
        )
        trnService.save(
            payee.portfolio,
            TrnRequest(
                payee.portfolio.id,
                listOf(leg(1, TrnType.DEPOSIT, "9000", "9000"), leg(3, TrnType.DEDUCTION, "400", "-400"))
            )
        )

        val listed = list(payee).single()

        assertThat(listed.path("batch").asString()).isEqualTo("recurring-id")
        assertThat(listed.path("payDate").asString()).isEqualTo("2026-11-01")
        assertThat(listed.path("netPay").decimalValue()).isEqualByComparingTo("8600")
        assertThat(listed.path("cpfAssetId").isNull).isTrue()

        call(
            put(path(listed)),
            payee.token,
            body = payee.body(tradeDate = "2026-11-01", gross = "9500", tax = "0", employee = "0", cpfAssetId = null)
        )

        assertThat(payee.trns().map { it.callerRef?.callerId }).containsExactly("2026-11-01-1")
        assertThat(list(payee).single().path("grossSalary").decimalValue()).isEqualByComparingTo("9500")
    }

    /** The owner's repeat on [PAY_DAY]; the next pay date is the server's to work out. */
    private fun repeat(payee: Payee): JsonNode =
        call(
            put(RECURRING),
            payee.token,
            body =
                mapOf(
                    "portfolioId" to payee.portfolio.id,
                    "cashAssetId" to payee.cash.id,
                    "grossSalary" to BigDecimal("10000"),
                    "tax" to BigDecimal("500"),
                    "dayOfMonth" to PAY_DAY
                )
        ).path("data")

    private fun nextRepeat(payee: Payee): LocalDate =
        LocalDate.parse(call(get(RECURRING), payee.token).path("data").path("nextPayDate").asString())

    private val nextPayDay: LocalDate get() = PayDates.onOrAfter(dateUtils.date, PAY_DAY)

    @Test
    fun `should refuse a second payslip for a pay date the owner already has`() {
        val payee = Payee("ps-twice")
        create(payee)

        call(post(ROOT), payee.token, status().isBadRequest, payee.body())
        call(post(ROOT), payee.token, status().isBadRequest, payee.body(portfolioId = payee.second().id))

        assertThat(list(payee)).hasSize(1)
    }

    @Test
    fun `should schedule the repeat on the next pay date from today`() {
        val payee = Payee("ps-repeat-today")

        assertThat(LocalDate.parse(repeat(payee).path("nextPayDate").asString())).isEqualTo(nextPayDay)
    }

    @Test
    fun `should schedule the repeat past a pay date already recorded`() {
        val payee = Payee("ps-repeat-recorded")
        create(payee, payee.body(tradeDate = nextPayDay.toString()))

        repeat(payee)

        assertThat(nextRepeat(payee)).isEqualTo(PayDates.next(nextPayDay, PAY_DAY))
    }

    @Test
    fun `should roll the repeat on when a payslip is recorded for its next pay date`() {
        val payee = Payee("ps-repeat-roll")
        repeat(payee)

        create(payee, payee.body(tradeDate = nextPayDay.toString()))

        assertThat(nextRepeat(payee)).isEqualTo(PayDates.next(nextPayDay, PAY_DAY))
    }

    @Test
    fun `should bring the repeat back to a pay date whose payslip was deleted`() {
        val payee = Payee("ps-repeat-back")
        val created = create(payee, payee.body(tradeDate = nextPayDay.toString()))
        repeat(payee)

        call(delete(path(created)), payee.token)

        assertThat(nextRepeat(payee)).isEqualTo(nextPayDay)
    }

    @Test
    fun `should not bring the repeat back to a past pay date when its payslip is deleted`() {
        val payee = Payee("ps-repeat-past")
        val past = PayDates.next(nextPayDay.minusMonths(2), PAY_DAY)
        val created = create(payee, payee.body(tradeDate = past.toString()))
        repeat(payee)

        call(delete(path(created)), payee.token)

        assertThat(nextRepeat(payee)).isEqualTo(nextPayDay)
    }

    companion object {
        private const val ROOT = "/payslips"
        private const val RECURRING = "/payslips/recurring"
        private const val PAY_DAY = 25
    }
}