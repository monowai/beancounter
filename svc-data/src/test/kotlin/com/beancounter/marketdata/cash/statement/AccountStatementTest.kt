package com.beancounter.marketdata.cash.statement

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PositionMoveRequest
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.CpfSource
import com.beancounter.common.model.Portfolio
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
import com.beancounter.marketdata.cash.CashAutoSettleService
import com.beancounter.marketdata.payslip.PayslipLegs
import com.beancounter.marketdata.payslip.PayslipRequest
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.TrnService
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/**
 * A bank account statement previewed against, and recorded into, a cash account, through MockMvc
 * against the H2 test database. Each test registers its own users.
 */
@SpringMvcDbTest
class AccountStatementTest {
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
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var trnService: TrnService

    @Autowired
    private lateinit var dateUtils: DateUtils

    /** The statement's last day; every line sits before it. */
    private val closing: LocalDate get() = dateUtils.date.minusDays(5)

    private fun day(before: Long): LocalDate = closing.minusDays(before)

    @BeforeEach
    fun configure() {
        enrichmentFactory.register(defaultEnricher)
    }

    /** A registered user with an SGD portfolio and a bank account. */
    private inner class Holder(
        val name: String,
        funded: Boolean = false
    ) {
        val helper = BcMvcHelper(mockMvc, mockAuthConfig.getUserToken(SystemUser(name, "$name@testing.com")))
        val token: Jwt = helper.token

        init {
            helper.registerUser()
        }

        private val funding =
            if (funded) helper.portfolio(PortfolioInput("$name-CASH", name, currency = SGD.code)).id else null
        val portfolio: Portfolio =
            helper.portfolio(PortfolioInput(name.uppercase(), name, currency = SGD.code, cashPortfolioId = funding))
        val bank: Asset = account("$name-BANK")
        val cpf: Asset = account("$name-CPF")

        private fun account(code: String): Asset =
            helper.asset(AssetRequest(AssetInput.toAccount(SGD, code, code, owner = "")))

        fun entry(
            type: TrnType,
            amount: String,
            date: LocalDate,
            status: TrnStatus = TrnStatus.SETTLED,
            callerRef: CallerRef = CallerRef(),
            settlesTo: Asset = bank,
            settleDate: LocalDate? = null,
            asset: Asset = bank,
            portfolio: Portfolio = this.portfolio,
            cashAmount: String =
                if (TrnType.isCashCredited(
                        type
                    )
                ) {
                    amount
                } else {
                    BigDecimal(amount).negate().toPlainString()
                }
        ): Trn {
            val value = BigDecimal(amount)
            val input =
                TrnInput(
                    callerRef = callerRef,
                    assetId = asset.id,
                    cashAssetId = settlesTo.id,
                    trnType = type,
                    quantity = value,
                    price = BigDecimal.ONE,
                    tradeCurrency = SGD.code,
                    cashCurrency = SGD.code,
                    tradeAmount = value,
                    cashAmount = BigDecimal(cashAmount),
                    tradeDate = date,
                    settleDate = settleDate,
                    status = status
                )
            return trnService.save(portfolio, TrnRequest(portfolio.id, listOf(input))).single()
        }

        /** A calculated payslip waiting to be accepted: 10,000 gross, 1,000 CPF, 500 tax, 8,500 net. */
        fun payslip(
            payDate: LocalDate,
            batch: String = "$name-pay"
        ) {
            val request =
                PayslipRequest(
                    portfolioId = portfolio.id,
                    cashAssetId = bank.id,
                    tradeDate = payDate,
                    grossSalary = BigDecimal("10000"),
                    tax = BigDecimal("500"),
                    cpfAssetId = cpf.id,
                    employeeContribution = BigDecimal("1000"),
                    buckets = mapOf("OA" to BigDecimal("2700")),
                    cpfSource = CpfSource.CALCULATED
                )
            val legs = PayslipLegs.build(batch, payDate, request, SGD.code).map { it.copy(status = TrnStatus.PROPOSED) }
            trnService.save(portfolio, TrnRequest(portfolio.id, legs))
        }

        fun trns(status: TrnStatus): List<Trn> =
            trnRepository.findByPortfolioId(portfolio.id, LocalDate.of(2100, 1, 1), status).toList()

        /** What the cash ladder says the account holds. */
        fun ladderBalance(): BigDecimal {
            val ladder = call("/trns/${portfolio.id}/cash-ladder/${bank.id}", token, "", request = ::get)
            val newest = ladder.path("data").path("trns").first()
            return ladder
                .path("balances")
                .path(newest.path("id").asString())
                .path("balance")
                .decimalValue()
        }

        fun cash(): BigDecimal = trns(TrnStatus.SETTLED).fold(BigDecimal.ZERO) { sum, trn -> sum + trn.cashAmount }

        fun preview(
            vararg lines: Map<String, Any?>,
            closingBalance: String? = null,
            closingDate: LocalDate = closing,
            currency: String = SGD.code,
            replacedUploadIds: List<String> = emptyList(),
            expect: ResultMatcher = status().isOk
        ): JsonNode =
            call(
                "/cash/statements/preview",
                token,
                mapOf(
                    "portfolioId" to portfolio.id,
                    "cashAssetId" to bank.id,
                    "lines" to lines.toList(),
                    "closingBalance" to closingBalance,
                    "closingDate" to closingDate.toString(),
                    "currency" to currency,
                    "replacedUploadIds" to replacedUploadIds
                ),
                expect
            ).path("data")

        fun commit(
            vararg lines: Map<String, Any?>,
            uploadId: String = "$name-upload",
            adjustment: String? = null,
            currency: String = SGD.code,
            expect: ResultMatcher = status().isOk
        ): JsonNode =
            call(
                "/cash/statements/commit",
                token,
                mapOf(
                    "portfolioId" to portfolio.id,
                    "cashAssetId" to bank.id,
                    "uploadId" to uploadId,
                    "lines" to lines.toList(),
                    "adjustment" to adjustment,
                    "closingDate" to closing.toString(),
                    "currency" to currency
                ),
                expect
            ).path("data")
    }

    /** Sets what [statementId] keeps in the holder's account: its closing balance and its expenses. */
    private fun Holder.keep(
        statementId: String,
        closingBalance: String,
        expenses: String? = null,
        uploadIds: List<String> = listOf("$name-upload"),
        closingDate: LocalDate = closing,
        currency: String = SGD.code,
        expect: ResultMatcher = status().isOk
    ): JsonNode =
        call(
            "/cash/statements/$statementId",
            token,
            mapOf(
                "portfolioId" to portfolio.id,
                "cashAssetId" to bank.id,
                "currency" to currency,
                "closingDate" to closingDate.toString(),
                "closingBalance" to closingBalance,
                "expenses" to expenses,
                "uploadIds" to uploadIds
            ),
            expect,
            ::put
        ).path("data")

    private fun Holder.removeStatement(statementId: String): JsonNode =
        call("/cash/statements/$statementId", token, emptyMap<String, Any>(), request = ::delete).path("data")

    private fun Holder.settled(): List<Triple<TrnType, LocalDate, String>> =
        trns(
            TrnStatus.SETTLED
        ).map { Triple(it.trnType, it.tradeDate, it.tradeAmount.stripTrailingZeros().toPlainString()) }

    private fun call(
        path: String,
        token: Jwt,
        body: Any,
        expect: ResultMatcher = status().isOk,
        request: (String) -> MockHttpServletRequestBuilder = ::post
    ): JsonNode =
        objectMapper.readTree(
            mockMvc
                .perform(
                    request(path)
                        .with(jwt().jwt(token))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(body))
                ).andExpect(expect)
                .andReturn()
                .response.contentAsString
                .ifBlank { "{}" }
        )

    private fun line(
        id: String,
        amount: String,
        date: LocalDate,
        credit: Boolean = false,
        salary: Boolean = false,
        vararg settles: Pair<String, Any?>
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "date" to date.toString(),
            "amount" to amount,
            "credit" to credit,
            "salary" to salary,
            "description" to "line $id"
        ) + settles

    private fun JsonNode.match(id: String): String =
        path("lines")
            .toList()
            .single { it.path("id").asString() == id }
            .path("match")
            .asString()

    private fun JsonNode.candidates(id: String): List<JsonNode> =
        path("lines")
            .toList()
            .single { it.path("id").asString() == id }
            .path("candidates")
            .toList()

    private fun JsonNode.payslip(id: String): Pair<String, Any?> = "payslip" to candidates(id).single().path("payslip")

    @Test
    fun `should settle a proposed payslip at the statement date when its net matches`() {
        val holder = Holder("ast-salary")
        holder.payslip(day(3))
        val paid = day(5)

        val preview = holder.preview(line("1", "8500.00", paid, credit = true, salary = true))
        assertThat(preview.match("1")).isEqualTo("SETTLES")
        holder.commit(line("1", "8500.00", paid, credit = true, settles = arrayOf(preview.payslip("1"))))

        assertThat(holder.trns(TrnStatus.PROPOSED)).isEmpty()
        val legs = holder.trns(TrnStatus.SETTLED)
        assertThat(legs).hasSize(4).allSatisfy { assertThat(it.tradeDate).isEqualTo(paid) }
        assertThat(legs.single { it.trnType == TrnType.ADD }.subAccounts).containsOnlyKeys("OA")
        assertThat(holder.cash()).isEqualByComparingTo("8500")
    }

    @Test
    fun `should only ask to check a payslip whose net differs from the salary paid`() {
        val holder = Holder("ast-differs")
        holder.payslip(day(3))
        val salary = line("1", "8400.00", day(3), credit = true, salary = true)

        val preview = holder.preview(salary)

        assertThat(preview.match("1")).isEqualTo("CHECK")
        assertThat(
            preview
                .candidates("1")
                .single()
                .path("amount")
                .decimalValue()
        ).isEqualByComparingTo("8500")
        holder.commit(salary + preview.payslip("1"), expect = status().isBadRequest)
        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should settle another proposed cash entry at the statement date`() {
        val holder = Holder("ast-proposed")
        val waiting = holder.entry(TrnType.WITHDRAWAL, "75.50", day(4), TrnStatus.PROPOSED)

        val preview = holder.preview(line("1", "75.50", day(2)))
        assertThat(preview.match("1")).isEqualTo("SETTLES")
        val trnId =
            preview
                .candidates("1")
                .single()
                .path("trnId")
                .asString()
        assertThat(trnId).isEqualTo(waiting.id)
        holder.commit(line("1", "75.50", day(2), settles = arrayOf("trnId" to trnId)))

        val settled = holder.trns(TrnStatus.SETTLED).single()
        assertThat(settled.id).isEqualTo(waiting.id)
        assertThat(settled.tradeDate).isEqualTo(day(2))
        assertThat(holder.trns(TrnStatus.PROPOSED)).isEmpty()
        assertThat(holder.cash()).isEqualByComparingTo("-75.50")
    }

    @Test
    fun `should find a card payment already entered by hand and each entry only once`() {
        val holder = Holder("ast-recorded")
        holder.entry(TrnType.WITHDRAWAL, "920.15", day(4))

        val preview = holder.preview(line("1", "920.15", day(8)), line("2", "920.15", day(4)))

        assertThat(preview.match("2")).describedAs("same day wins over the earlier line").isEqualTo("RECORDED")
        assertThat(preview.match("1")).isEqualTo("NEW")
        assertThat(holder.preview(line("1", "920.15", day(4), credit = true)).match("1"))
            .describedAs("money the other way")
            .isEqualTo("NEW")
        assertThat(holder.preview(line("1", "920.15", day(12))).match("1")).describedAs("too far").isEqualTo("NEW")
    }

    @Test
    fun `should find the cash leg of a Friday trade the bank paid after the weekend`() {
        val holder = Holder("ast-weekend")
        val friday = closing.minusDays(7).with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY))
        val tuesday = friday.plusDays(4)
        val leg = { id: String -> CallerRef(CashAutoSettleService.AUTO_PROVIDER, "trade-$id", "leg-$id") }
        holder.entry(TrnType.WITHDRAWAL, "1000", friday, callerRef = leg("1"), settleDate = tuesday)
        // An older leg has no settle date.
        holder.entry(TrnType.WITHDRAWAL, "2000", friday, callerRef = leg("2"))

        val preview = holder.preview(line("1", "1000.00", tuesday), line("2", "2000.00", tuesday))

        assertThat(listOf("1", "2").map { preview.match(it) }).containsExactly("RECORDED", "RECORDED")
        assertThat(recorded(preview)).isEqualByComparingTo("-3000")
    }

    @Test
    fun `should leave cash the bank pays after the statement closes out of its balance`() {
        val holder = Holder("ast-unsettled")
        val leg = CallerRef(CashAutoSettleService.AUTO_PROVIDER, "trade", "leg")
        holder.entry(TrnType.WITHDRAWAL, "1000", day(1), callerRef = leg, settleDate = closing.plusDays(1))
        holder.entry(TrnType.WITHDRAWAL, "18.40", day(3))

        val preview = holder.preview(line("1", "18.40", day(3)))

        assertThat(recorded(preview)).isEqualByComparingTo("-18.40")
    }

    @Test
    fun `should count a trade's cash in a balance set after the trade and before the bank paid`() {
        val holder = Holder("ast-between")
        val leg = CallerRef(CashAutoSettleService.AUTO_PROVIDER, "ast-between", "leg")
        holder.entry(TrnType.DEPOSIT, "6000", day(20))
        holder.entry(TrnType.WITHDRAWAL, "1000", day(6), callerRef = leg, settleDate = day(4))
        holder.entry(TrnType.BALANCE, "5000", day(5))
        val paid = line("1", "1000.00", day(4))

        // An account moves on the trade date, so the balance set the day after has the 1000 in it.
        val preview = holder.preview(paid)
        assertThat(preview.match("1")).isEqualTo("RECORDED")
        assertThat(recorded(preview)).isEqualByComparingTo("5000")
        assertThat(recorded(preview)).isEqualByComparingTo(holder.ladderBalance())
        assertThat(recorded(holder.preview(paid, closingDate = day(4)))).isEqualByComparingTo("5000")
    }

    private fun recorded(preview: JsonNode): BigDecimal = preview.path("balance").path("recorded").decimalValue()

    @Test
    fun `should find a settled payslip by its net pay`() {
        val holder = Holder("ast-paid")
        holder.payslip(day(3))
        val salary = line("1", "8500.00", day(3), credit = true, salary = true)
        holder.commit(salary + holder.preview(salary).payslip("1"))

        assertThat(holder.preview(salary).match("1")).isEqualTo("RECORDED")
    }

    @Test
    fun `should leave the choice to the user when two entries fit`() {
        val holder = Holder("ast-choose")
        holder.entry(TrnType.WITHDRAWAL, "40", day(4), TrnStatus.PROPOSED)
        holder.entry(TrnType.WITHDRAWAL, "40", day(2), TrnStatus.PROPOSED)

        val preview = holder.preview(line("1", "40.00", day(3)))

        assertThat(preview.match("1")).isEqualTo("CHOOSE")
        assertThat(preview.candidates("1")).hasSize(2)
    }

    @Test
    fun `should not offer a line the entry another line is sure to be`() {
        val holder = Holder("ast-claimed")
        val earlier = holder.entry(TrnType.WITHDRAWAL, "40", day(12), TrnStatus.PROPOSED)
        holder.entry(TrnType.WITHDRAWAL, "40", day(9), TrnStatus.PROPOSED)

        // Lines 1 and 2 are near both entries; line 3 is near the later one only.
        val preview =
            holder.preview(line("1", "40.00", day(10)), line("2", "40.00", day(10)), line("3", "40.00", day(3)))

        assertThat(preview.match("3")).isEqualTo("SETTLES")
        assertThat(preview.match("1")).isEqualTo("SETTLES")
        assertThat(preview.candidates("1").map { it.path("trnId").asString() }).containsExactly(earlier.id)
        assertThat(preview.match("2")).describedAs("both entries are taken").isEqualTo("NEW")
    }

    @Test
    fun `should find two equal payments each their own recorded entry`() {
        val holder = Holder("ast-equal")
        holder.entry(TrnType.WITHDRAWAL, "4.50", day(4))
        holder.entry(TrnType.WITHDRAWAL, "4.50", day(4))

        val preview =
            holder.preview(line("1", "4.50", day(4)), line("2", "4.50", day(4)), line("3", "4.50", day(4)))

        assertThat(listOf("1", "2", "3").map { preview.match(it) }).containsExactly("RECORDED", "RECORDED", "NEW")
    }

    @Test
    fun `should never match the withdrawals of a month's recorded spend`() {
        val holder = Holder("ast-spend")
        holder.entry(TrnType.WITHDRAWAL, "300", day(3), callerRef = CallerRef("SPEND", day(3).toString().take(7), "s"))

        assertThat(holder.preview(line("1", "300.00", day(3))).match("1")).isEqualTo("NEW")
    }

    @Test
    fun `should post each new line once on its own date`() {
        val holder = Holder("ast-post")
        val lines = arrayOf(line("1", "18.40", day(6)), line("2", "3.12", day(1), credit = true))

        holder.commit(*lines)
        holder.commit(*lines, expect = status().isBadRequest)

        val posted = holder.trns(TrnStatus.SETTLED).sortedBy { it.tradeDate }
        assertThat(posted.map { it.trnType }).containsExactly(TrnType.WITHDRAWAL, TrnType.DEPOSIT)
        assertThat(posted.map { it.tradeDate }).containsExactly(day(6), day(1))
        assertThat(posted.map { it.cashAsset?.id }).containsOnly(holder.bank.id)
        assertThat(posted.first().comments).isEqualTo("line 1")
        assertThat(holder.cash()).isEqualByComparingTo("-15.28")
        assertThat(holder.preview(*lines).match("1")).describedAs("read again").isEqualTo("RECORDED")
    }

    @Test
    fun `should record nothing when one line is refused`() {
        val holder = Holder("ast-atomic")
        val gone = line("2", "5.00", day(1), settles = arrayOf("trnId" to "no-such-trn"))

        holder.commit(line("1", "18.40", day(6)), gone, expect = status().isBadRequest)
        holder.commit(line("1", "18.40", dateUtils.date.plusDays(3)), expect = status().isBadRequest)
        holder.commit(line("1", "-18.40", day(1)), expect = status().isBadRequest)
        holder.commit(line("1", "1.00", day(1)), line("1", "2.00", day(1)), expect = status().isBadRequest)

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should show the gap to the closing balance and post it only when asked`() {
        val holder = Holder("ast-gap")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.entry(TrnType.WITHDRAWAL, "50", day(4))
        holder.entry(TrnType.DEPOSIT, "999", closing.plusDays(1))
        val lines = arrayOf(line("1", "50.00", day(4)), line("2", "100.00", day(2)))

        val balance = holder.preview(*lines, closingBalance = "860.00").path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("950")
        assertThat(balance.path("after").decimalValue()).isEqualByComparingTo("850")
        assertThat(balance.path("gap").decimalValue()).isEqualByComparingTo("10")

        holder.commit(lines[1])
        assertThat(holder.cash()).describedAs("no adjustment by itself").isEqualByComparingTo("1849")
        holder.commit(uploadId = "ast-gap-2", adjustment = "10.00")

        val adjusted = holder.trns(TrnStatus.SETTLED).single { it.tradeAmount.compareTo(BigDecimal.TEN) == 0 }
        assertThat(adjusted.trnType).isEqualTo(TrnType.DEPOSIT)
        assertThat(adjusted.tradeDate).isEqualTo(closing)
        assertThat(
            holder
                .preview(*lines, closingBalance = "860.00")
                .path("balance")
                .path("gap")
                .decimalValue()
        ).isEqualByComparingTo("0")
    }

    @Test
    fun `should count from the last balance set on or before the closing date`() {
        val holder = Holder("ast-balance")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.entry(TrnType.BALANCE, "300", day(15))
        holder.entry(TrnType.BALANCE, "500", day(10))
        holder.entry(TrnType.WITHDRAWAL, "70", day(10))
        holder.entry(TrnType.WITHDRAWAL, "40", day(5))
        holder.entry(TrnType.BALANCE, "9000", closing.plusDays(1))

        val balance = holder.preview(line("1", "25.00", day(2)), closingBalance = "435.00").path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("460")
        assertThat(balance.path("after").decimalValue()).isEqualByComparingTo("435")
        assertThat(balance.path("gap").decimalValue()).isEqualByComparingTo("0")
    }

    @Test
    fun `should count a balance set on the closing date itself`() {
        val holder = Holder("ast-on-closing")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.entry(TrnType.BALANCE, "640", closing)

        val balance = holder.preview(line("1", "25.00", closing), closingBalance = "640.00").path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("640")
        assertThat(balance.path("gap").decimalValue()).isEqualByComparingTo("0")
    }

    @Test
    fun `should leave the balance alone for a new line dated up to the day it was set`() {
        val holder = Holder("ast-absorbed")
        holder.entry(TrnType.BALANCE, "500", day(10))

        val balance =
            holder
                .preview(line("1", "30.00", day(12)), line("2", "20.00", day(10)), line("3", "5.00", day(9)))
                .path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("500")
        assertThat(balance.path("after").decimalValue()).isEqualByComparingTo("495")
    }

    @Test
    fun `should let go of the account when an expense becomes the balance of another asset`() {
        val holder = Holder("ast-other")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        val paidFromBank = holder.entry(TrnType.EXPENSE, "300", day(5), asset = holder.cpf)
        val edited =
            TrnInput(
                assetId = holder.cpf.id,
                trnType = TrnType.BALANCE,
                price = BigDecimal.ONE,
                tradeCurrency = SGD.code,
                tradeAmount = BigDecimal("9000"),
                tradeDate = day(5),
                status = TrnStatus.SETTLED
            )
        val saved =
            trnService
                .patch(holder.portfolio, paidFromBank, edited)
                .data.trns
                .single()

        assertThat(listOf(saved.cashAssetId, saved.cashCurrencyCode)).containsOnlyNulls()
        val balance = holder.preview(line("1", "25.00", day(6))).path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("1000")
        assertThat(balance.path("after").decimalValue()).isEqualByComparingTo("975")
    }

    @Test
    fun `should take money out for a withdrawal whose cash amount was sent unsigned`() {
        val holder = Holder("ast-unsigned")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.entry(TrnType.WITHDRAWAL, "40", day(5), cashAmount = "40")

        val balance = holder.preview(line("1", "25.00", day(2))).path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("960")
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-120.50"])
    fun `should count from an account set to zero or overdrawn`(set: String) {
        val holder = Holder("ast-set${set.filter { it.isDigit() }}")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.entry(TrnType.BALANCE, set, day(10))

        val balance = holder.preview(line("1", "10.00", day(2), credit = true)).path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo(set)
        assertThat(balance.path("after").decimalValue()).isEqualByComparingTo(BigDecimal(set) + BigDecimal.TEN)
    }

    @Test
    fun `should not reach another user's portfolio, account or entries`() {
        val holder = Holder("ast-mine")
        val other = Holder("ast-theirs")
        other.payslip(day(3))
        val theirs = other.entry(TrnType.WITHDRAWAL, "40", day(3), TrnStatus.PROPOSED)
        val body =
            mapOf(
                "portfolioId" to other.portfolio.id,
                "cashAssetId" to other.bank.id,
                "uploadId" to "u",
                "currency" to SGD.code,
                "lines" to listOf(line("1", "1.00", day(1)))
            )

        call("/cash/statements/preview", holder.token, body, status().isNotFound)
        call("/cash/statements/commit", holder.token, body, status().isNotFound)
        call(
            "/cash/statements/commit",
            holder.token,
            body + ("portfolioId" to holder.portfolio.id),
            status().isBadRequest
        )
        holder.commit(
            line("1", "40.00", day(3), settles = arrayOf("trnId" to theirs.id)),
            expect = status().isBadRequest
        )
        holder.commit(
            line(
                "1",
                "8500.00",
                day(3),
                credit = true,
                settles = arrayOf("payslip" to mapOf("batch" to "ast-theirs-pay", "payDate" to day(3).toString()))
            ),
            expect = status().isNotFound
        )
        assertThat(other.trns(TrnStatus.SETTLED)).isEmpty()
        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should let two users record the same upload id`() {
        val first = Holder("ast-one")
        val second = Holder("ast-two")

        first.commit(line("1", "5.00", day(1)), uploadId = "shared")
        second.commit(line("1", "5.00", day(1)), uploadId = "shared")

        assertThat(second.cash()).isEqualByComparingTo("-5")
    }

    @Test
    fun `should keep a dividend's own date when the bank shows it paid`() {
        val holder = Holder("ast-dividend")
        val dividend = holder.entry(TrnType.DIVI, "12.00", day(3), TrnStatus.PROPOSED)

        holder.commit(line("1", "12.00", day(1), credit = true, settles = arrayOf("trnId" to dividend.id)))

        val settled = holder.trns(TrnStatus.SETTLED).single()
        assertThat(settled.id).isEqualTo(dividend.id)
        assertThat(settled.tradeDate).isEqualTo(day(3))
    }

    @Test
    fun `should say what settling an entry did to its funding portfolio's cash`() {
        val holder = Holder("ast-warned", funded = true)
        val waiting = holder.entry(TrnType.EXPENSE, "40", day(3), TrnStatus.PROPOSED)

        val committed = holder.commit(line("1", "40.00", day(3), settles = arrayOf("trnId" to waiting.id)))

        val warnings = committed.path("warnings").toList().map { it.asString() }
        assertThat(warnings).singleElement().asString().contains("overdraw")
    }

    @Test
    fun `should not settle a trade's own transfer without the trade`() {
        val holder = Holder("ast-transfer")
        val leg =
            holder.entry(
                TrnType.WITHDRAWAL,
                "60",
                day(3),
                TrnStatus.PROPOSED,
                CallerRef(CashAutoSettleService.AUTO_PROVIDER, "ast-trade", "ast-leg")
            )
        val shown = line("1", "60.00", day(3))

        assertThat(holder.preview(shown).match("1")).isEqualTo("NEW")
        holder.commit(shown + ("trnId" to leg.id), expect = status().isBadRequest)
    }

    @Test
    fun `should not settle an entry whose cash is in another account`() {
        val holder = Holder("ast-elsewhere")
        val elsewhere = holder.entry(TrnType.BUY, "40", day(3), TrnStatus.PROPOSED, settlesTo = holder.cpf)
        val shown = line("1", "40.00", day(3))

        assertThat(holder.preview(shown).match("1")).isEqualTo("NEW")
        holder.commit(shown + ("trnId" to elsewhere.id), expect = status().isBadRequest)

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should put a settled payslip back when a later line is refused`() {
        val holder = Holder("ast-rollback")
        holder.payslip(day(3))
        val salary = line("1", "8500.00", day(3), credit = true, salary = true)
        val settles = salary + holder.preview(salary).payslip("1")

        holder.commit(settles, line("2", "5.00", day(1)) + ("trnId" to "gone"), expect = status().isBadRequest)

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
        assertThat(holder.trns(TrnStatus.PROPOSED)).hasSize(4)
    }

    @Test
    fun `should not let two lines settle one entry`() {
        val holder = Holder("ast-twice")
        val waiting = holder.entry(TrnType.WITHDRAWAL, "40", day(3), TrnStatus.PROPOSED)

        holder.commit(
            line("1", "40.00", day(3)) + ("trnId" to waiting.id),
            line("2", "40.00", day(2)) + ("trnId" to waiting.id),
            expect = status().isBadRequest
        )

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should leave a payslip's CPF in the portfolio it was moved to`() {
        val holder = Holder("ast-split")
        holder.payslip(day(3))
        val elsewhere = holder.helper.portfolio(PortfolioInput("AST-SPLIT-2", "ast-split 2", currency = SGD.code))
        call(
            "/trns/move",
            holder.token,
            PositionMoveRequest(
                sourcePortfolioId = holder.portfolio.id,
                targetPortfolioId = elsewhere.id,
                assetId = holder.cpf.id
            )
        )
        val salary = line("1", "8500.00", day(3), credit = true, salary = true)

        holder.commit(salary + holder.preview(salary).payslip("1"), expect = status().isBadRequest)

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
        assertThat(holder.trns(TrnStatus.PROPOSED)).hasSize(3)
        val moved = trnRepository.findByPortfolioId(elsewhere.id, LocalDate.of(2100, 1, 1), TrnStatus.PROPOSED)
        assertThat(moved.map { it.trnType }).containsExactly(TrnType.ADD)
    }

    @Test
    fun `should not let two lines settle one payslip`() {
        val holder = Holder("ast-pay-twice")
        holder.payslip(day(3))
        val salary = line("1", "8500.00", day(3), credit = true, salary = true)
        val settles = salary + holder.preview(salary).payslip("1")

        holder.commit(settles, settles + ("id" to "2"), expect = status().isBadRequest)

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
        assertThat(holder.trns(TrnStatus.PROPOSED)).hasSize(4)
    }

    @Test
    fun `should refuse to preview a statement dated in the future`() {
        val holder = Holder("ast-future")

        val toCome = dateUtils.date.plusDays(3)

        holder.preview(line("1", "40.00", toCome), expect = status().isBadRequest)
        holder.preview(line("1", "40.00", day(1)), closingDate = toCome, expect = status().isBadRequest)
    }

    @Test
    fun `should refuse a statement in another currency than the account`() {
        val holder = Holder("ast-currency")
        val shown = line("1", "40.00", day(3))

        holder.preview(shown, currency = "USD", expect = status().isBadRequest)
        holder.commit(shown, currency = "USD", expect = status().isBadRequest)

        assertThat(holder.trns(TrnStatus.SETTLED)).isEmpty()
    }

    @Test
    fun `should replace the lines a statement posted with its closing balance and expenses`() {
        val holder = Holder("ast-keep")
        holder.commit(
            line("1", "25.00", day(2)),
            line("2", "300.00", day(1), credit = true),
            adjustment = "5.00"
        )
        val own = holder.entry(TrnType.WITHDRAWAL, "40", day(4))

        val kept = holder.keep("st-1", closingBalance = "812.50", expenses = "25.00")

        assertThat(kept.path("removed").asInt()).isEqualTo(3)
        assertThat(holder.settled()).containsExactlyInAnyOrder(
            Triple(TrnType.WITHDRAWAL, own.tradeDate, "40"),
            Triple(TrnType.WITHDRAWAL, closing, "25"),
            Triple(TrnType.BALANCE, closing, "812.5")
        )
        assertThat(
            holder
                .preview(closingBalance = "812.50")
                .path("balance")
                .path("recorded")
                .decimalValue()
        ).isEqualByComparingTo("812.50")
        assertThat(holder.trns(TrnStatus.SETTLED).mapNotNull { it.callerRef }.filter { it.provider == "STATEMENT" })
            .hasSize(2)
            .allMatch { it.batch == "st-1" }
    }

    @Test
    fun `should keep what a statement settled when its lines go`() {
        val holder = Holder("ast-keep-pay")
        holder.payslip(day(3))
        val pay = line("1", "8500.00", day(2), credit = true, salary = true)
        val matched = holder.preview(pay)
        holder.commit(pay + matched.payslip("1"), line("2", "20.00", day(1)))

        val kept = holder.keep("st-1", closingBalance = "9000")

        assertThat(kept.path("removed").asInt()).isEqualTo(1)
        val legs = holder.trns(TrnStatus.SETTLED).filter { it.callerRef?.provider == PayslipLegs.PROVIDER }
        assertThat(legs).isNotEmpty().allMatch { it.tradeDate == day(2) }
        assertThat(holder.trns(TrnStatus.PROPOSED)).isEmpty()
    }

    @Test
    fun `should hold one balance and one expenses entry however often a statement is saved`() {
        val holder = Holder("ast-keep-again")
        holder.keep("st-1", closingBalance = "100", expenses = "30")
        holder.keep("st-1", closingBalance = "-20.50", expenses = "45.10")

        assertThat(holder.settled()).containsExactlyInAnyOrder(
            Triple(TrnType.WITHDRAWAL, closing, "45.1"),
            Triple(TrnType.BALANCE, closing, "-20.5")
        )

        holder.keep("st-1", closingBalance = "0")

        assertThat(holder.settled()).containsExactly(Triple(TrnType.BALANCE, closing, "0"))
    }

    @Test
    fun `should put expenses that are more refunds than spend into the account`() {
        val holder = Holder("ast-keep-refund")

        holder.keep("st-1", closingBalance = "100", expenses = "-12.00")

        assertThat(holder.settled()).contains(Triple(TrnType.DEPOSIT, closing, "12"))
    }

    @Test
    fun `should not move today's balance for an older statement`() {
        val holder = Holder("ast-keep-older")
        holder.keep("st-2", closingBalance = "700", closingDate = closing)
        holder.keep("st-1", closingBalance = "50", closingDate = day(31))

        val balance = holder.preview().path("balance")

        assertThat(balance.path("recorded").decimalValue()).isEqualByComparingTo("700")
    }

    @Test
    fun `should not match a line to another statement's expenses entry`() {
        val holder = Holder("ast-keep-match")
        holder.keep("st-1", closingBalance = "700", expenses = "25.00", closingDate = day(3))

        assertThat(holder.preview(line("1", "25.00", day(2))).match("1")).isEqualTo("NEW")
    }

    @Test
    fun `should match lines as new against an account read without the lines they are to replace`() {
        val holder = Holder("ast-keep-replaced")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.commit(line("1", "25.00", day(2)), uploadId = "up-1")
        val shown = line("1", "25.00", day(2))

        assertThat(holder.preview(shown).match("1")).isEqualTo("RECORDED")

        val preview = holder.preview(shown, replacedUploadIds = listOf("up-1"))

        assertThat(preview.match("1")).isEqualTo("NEW")
        assertThat(preview.path("balance").path("recorded").decimalValue()).isEqualByComparingTo("1000")
    }

    @Test
    fun `should settle an entry from an upload posted before, but post nothing from it again`() {
        val holder = Holder("ast-keep-settle")
        val paid = day(3)
        holder.commit(line("1", "8500.00", paid, credit = true), uploadId = "up-1")
        holder.payslip(paid)
        val shown = line("1", "8500.00", paid, credit = true, salary = true)
        val preview = holder.preview(shown, replacedUploadIds = listOf("up-1"))
        assertThat(preview.match("1")).isEqualTo("SETTLES")
        val settles = line("1", "8500.00", paid, credit = true, settles = arrayOf(preview.payslip("1")))

        holder.commit(settles, line("2", "5.00", paid), uploadId = "up-1", expect = status().isBadRequest)
        assertThat(holder.trns(TrnStatus.PROPOSED)).isNotEmpty()

        holder.commit(settles, uploadId = "up-1")
        assertThat(holder.trns(TrnStatus.PROPOSED)).isEmpty()
    }

    @Test
    fun `should remove only the statement's own entries when it is deleted`() {
        val holder = Holder("ast-keep-delete")
        holder.entry(TrnType.DEPOSIT, "1000", day(20))
        holder.keep("st-1", closingBalance = "700", expenses = "25.00")
        holder.keep("st-2", closingBalance = "650", closingDate = day(31))

        assertThat(holder.removeStatement("st-1").path("removed").asInt()).isEqualTo(2)

        assertThat(holder.settled()).containsExactlyInAnyOrder(
            Triple(TrnType.DEPOSIT, day(20), "1000"),
            Triple(TrnType.BALANCE, day(31), "650")
        )
        assertThat(holder.removeStatement("st-1").path("removed").asInt()).isZero()
    }

    @Test
    fun `should keep a posted line the user has since made a trade`() {
        val holder = Holder("ast-keep-edited")
        holder.commit(line("1", "25.00", day(2)), line("2", "30.00", day(1)))
        val posted = holder.trns(TrnStatus.SETTLED).first { it.tradeAmount.compareTo(BigDecimal("25")) == 0 }
        trnService.patch(
            holder.portfolio,
            posted,
            TrnInput(
                callerRef = posted.callerRef ?: CallerRef(),
                assetId = holder.cpf.id,
                cashAssetId = holder.bank.id,
                trnType = TrnType.BUY,
                quantity = BigDecimal.ONE,
                price = BigDecimal("25"),
                tradeCurrency = SGD.code,
                tradeAmount = BigDecimal("25"),
                tradeDate = day(2),
                status = TrnStatus.SETTLED
            )
        )

        assertThat(
            holder
                .keep("st-1", closingBalance = "700")
                .path("removed")
                .asInt()
        ).isEqualTo(1)
        assertThat(holder.settled().map { it.first }).containsExactlyInAnyOrder(TrnType.BUY, TrnType.BALANCE)
    }

    @Test
    fun `should refuse to set a balance while another portfolio holds money in the account`() {
        val holder = Holder("ast-keep-two")
        val other =
            holder.helper.portfolio(PortfolioInput("AST-KEEP-TWO-B", "other", currency = SGD.code))
        holder.commit(line("1", "25.00", day(2)))
        val held = holder.entry(TrnType.DEPOSIT, "60", day(20), portfolio = other)

        holder.keep("st-1", closingBalance = "700", expect = status().isBadRequest)

        assertThat(holder.settled()).containsExactly(Triple(TrnType.WITHDRAWAL, day(2), "25"))

        holder.entry(TrnType.WITHDRAWAL, "60", held.tradeDate, portfolio = other)
        holder.keep("st-1", closingBalance = "700")
    }

    @Test
    fun `should refuse a balance in another currency or dated in the future`() {
        val holder = Holder("ast-keep-bad")

        holder.keep("st-1", closingBalance = "700", currency = "USD", expect = status().isBadRequest)
        holder.keep(
            "st-1",
            closingBalance = "700",
            closingDate = dateUtils.date.plusDays(3),
            expect = status().isBadRequest
        )

        assertThat(holder.settled()).isEmpty()
    }

    @Test
    fun `should not touch another user's statement or posted lines`() {
        val holder = Holder("ast-keep-mine")
        holder.commit(line("1", "25.00", day(2)), uploadId = "shared-upload")
        holder.keep("shared", closingBalance = "700", uploadIds = emptyList())
        val before = holder.settled()
        val other = Holder("ast-keep-theirs")

        other.keep("shared", closingBalance = "10", uploadIds = listOf("shared-upload"))
        assertThat(other.removeStatement("shared").path("removed").asInt()).isEqualTo(1)
        call(
            "/cash/statements/shared",
            other.token,
            mapOf(
                "portfolioId" to holder.portfolio.id,
                "cashAssetId" to holder.bank.id,
                "currency" to SGD.code,
                "closingDate" to closing.toString(),
                "closingBalance" to "1"
            ),
            status().isNotFound,
            ::put
        )

        assertThat(holder.settled()).containsExactlyInAnyOrderElementsOf(before)
    }
}