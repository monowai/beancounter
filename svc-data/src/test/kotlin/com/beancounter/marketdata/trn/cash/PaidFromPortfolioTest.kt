package com.beancounter.marketdata.trn.cash

import com.beancounter.auth.MockAuthConfig
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PositionMoveRequest
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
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
import com.beancounter.common.utils.AssetUtils
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.PORTFOLIO_ROOT
import com.beancounter.marketdata.utils.RegistrationUtils
import com.beancounter.marketdata.utils.TRNS_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An expense stays in the portfolio of what it is for; its cash leaves the portfolio chosen to pay. */
@SpringMvcDbTest
class PaidFromPortfolioTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var shares: PortfolioShareRepository

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var assetService: AssetService

    private fun usd() =
        assetService.handle(AssetRequest(mapOf(USD.code to AssetUtils.getCash(USD.code)))).data.getValue(USD.code)

    private inner class Holder {
        private val token = RegistrationUtils.registerUser(mockMvc, mockAuthConfig.getUserToken(SystemUser()))
        private val helper = BcMvcHelper(mockMvc, token)
        val property = portfolio()
        val bank = portfolio()

        fun portfolio(fundedBy: Portfolio? = null): Portfolio =
            helper.portfolio(
                PortfolioInput("PF${UUID.randomUUID().toString().take(8)}", cashPortfolioId = fundedBy?.id)
            )

        fun account(code: String): Asset =
            helper.asset(AssetRequest(AssetInput.toAccount(USD, code, code, owner = property.owner.id)))

        fun recordFor(
            asset: Asset,
            comments: String? = null
        ) = assertOk(
            send(
                post(TRNS_ROOT),
                TrnRequest(property.id, listOf(input(bank.id).copy(assetId = asset.id, comments = comments)))
            )
        )

        fun describe(
            trnId: String,
            comments: String
        ) = assertOk(
            send(
                patch("$TRNS_ROOT/{portfolioId}/{trnId}", property.id, trnId),
                input(bank.id).copy(comments = comments)
            )
        )

        fun record(
            paidFrom: String?,
            portfolio: Portfolio = property,
            type: TrnType = TrnType.EXPENSE
        ): MockHttpServletResponse =
            send(post(TRNS_ROOT), TrnRequest(portfolio.id, listOf(input(paidFrom, type = type))))

        fun recorded(
            paidFrom: Portfolio?,
            portfolio: Portfolio = property,
            type: TrnType = TrnType.EXPENSE
        ): String {
            val response = record(paidFrom?.id, portfolio, type)
            assertThat(response.status).`as`(response.contentAsString).isEqualTo(200)
            val saved =
                objectMapper
                    .readValue(response.contentAsString, TrnResponse::class.java)
                    .data.trns
                    .single()
            assertThat(saved.cashPortfolioId).isEqualTo(paidFrom?.id)
            return saved.id
        }

        fun edit(
            trnId: String,
            paidFrom: Portfolio?,
            amount: String = "100",
            portfolio: Portfolio = property,
            type: TrnType = TrnType.EXPENSE
        ): MockHttpServletResponse =
            send(
                patch("$TRNS_ROOT/{portfolioId}/{trnId}", portfolio.id, trnId),
                input(paidFrom?.id, amount, type)
            )

        fun move(
            from: Portfolio,
            to: Portfolio
        ): MockHttpServletResponse = send(post("$TRNS_ROOT/move"), PositionMoveRequest(from.id, to.id, usd().id))

        fun merge(
            from: Portfolio,
            to: Portfolio
        ): MockHttpServletResponse =
            send(post("$PORTFOLIO_ROOT/{from}/merge/{to}", from.id, to.id), emptyMap<String, String>())

        private fun input(
            paidFrom: String?,
            amount: String = "100",
            type: TrnType = TrnType.EXPENSE
        ): TrnInput {
            val usd = usd()
            return TrnInput(
                callerRef = CallerRef("TEST", "paid-from", UUID.randomUUID().toString()),
                assetId = usd.id,
                cashAssetId = usd.id,
                trnType = type,
                quantity = BigDecimal.ONE,
                price = BigDecimal(amount),
                tradeAmount = BigDecimal(amount),
                cashAmount = BigDecimal(amount).let { if (type == TrnType.EXPENSE) it.negate() else it },
                tradeCurrency = USD.code,
                cashCurrency = USD.code,
                tradeDate = LocalDate.of(2026, 1, 5),
                status = TrnStatus.SETTLED,
                cashPortfolioId = paidFrom
            )
        }

        private fun send(
            request: MockHttpServletRequestBuilder,
            body: Any
        ): MockHttpServletResponse =
            mockMvc
                .perform(
                    request
                        .with(jwt().jwt(token))
                        .content(objectMapper.writeValueAsBytes(body))
                        .contentType(MediaType.APPLICATION_JSON)
                ).andReturn()
                .response
    }

    private fun share(
        portfolio: Portfolio,
        with: Holder
    ) = shares.save(
        PortfolioShare(
            portfolio = portfolio,
            sharedWith = with.bank.owner,
            createdBy = portfolio.owner,
            accessLevel = ShareAccessLevel.FULL,
            status = ShareStatus.ACTIVE
        )
    )

    private fun entries(portfolio: Portfolio): List<Trn> =
        trnRepository.findAll().filter { it.portfolio.id == portfolio.id }

    private fun assertCash(
        portfolio: Portfolio,
        amount: String
    ) = assertThat(entries(portfolio).sumOf { it.cashAmount }).isEqualByComparingTo(amount)

    private fun assertOk(response: MockHttpServletResponse) =
        assertThat(response.status).`as`(response.contentAsString).isEqualTo(200)

    private fun payerOf(trnId: String) = trnRepository.findById(trnId).get().cashPortfolioId

    @Test
    fun `should take an expense from the cash of the chosen portfolio`() {
        val ann = Holder()

        ann.recorded(paidFrom = ann.bank)

        assertThat(entries(ann.property).map { it.trnType })
            .containsExactlyInAnyOrder(TrnType.EXPENSE, TrnType.DEPOSIT)
        assertCash(ann.property, "0")
        assertCash(ann.bank, "-100")
    }

    @Test
    fun `should describe the cash with the code the owner reads, without the owner id`() {
        val ann = Holder()

        ann.recordFor(ann.account("APT"))

        assertThat(entries(ann.bank).single().comments).isEqualTo("Auto-settle for EXPENSE APT")
    }

    @Test
    fun `should describe the cash as the person described the expense`() {
        val ann = Holder()

        ann.recordFor(ann.account("APT"), comments = "Special levy")

        assertThat(entries(ann.bank).single().comments).isEqualTo("Special levy")
    }

    @Test
    fun `should change the description of the cash with that of the expense`() {
        val ann = Holder()
        val expense = ann.recorded(paidFrom = ann.bank)

        ann.describe(expense, "Water rates")

        assertThat(entries(ann.bank).single().comments).isEqualTo("Water rates")
    }

    @Test
    fun `should pay an income into the cash of the chosen portfolio`() {
        val ann = Holder()

        ann.recorded(paidFrom = ann.bank, type = TrnType.INCOME)

        assertCash(ann.property, "0")
        assertCash(ann.bank, "100")
    }

    @Test
    fun `should use the chosen portfolio before the one that funds the portfolio`() {
        val ann = Holder()
        val funded = ann.portfolio(fundedBy = ann.bank)
        val chosen = ann.portfolio()

        ann.recorded(paidFrom = chosen, portfolio = funded)
        assertCash(chosen, "-100")
        assertCash(ann.bank, "0")

        ann.recorded(paidFrom = funded, portfolio = funded)
        assertCash(funded, "-100")
        assertCash(ann.bank, "0")
    }

    @Test
    fun `should keep the chosen portfolio when an edit does not name one`() {
        val ann = Holder()
        val expense = ann.recorded(paidFrom = ann.bank)

        assertOk(ann.edit(expense, paidFrom = null, amount = "120"))

        assertThat(payerOf(expense)).isEqualTo(ann.bank.id)
        assertCash(ann.property, "0")
        assertCash(ann.bank, "-120")
    }

    @Test
    fun `should move the cash when an edit names another portfolio`() {
        val ann = Holder()
        val other = ann.portfolio()
        val expense = ann.recorded(paidFrom = null)
        assertCash(ann.property, "-100")

        assertOk(ann.edit(expense, paidFrom = ann.bank))
        assertCash(ann.property, "0")
        assertCash(ann.bank, "-100")

        assertOk(ann.edit(expense, paidFrom = other))
        assertCash(ann.bank, "0")
        assertCash(other, "-100")
    }

    @Test
    fun `should return the cash when an edit names the portfolio of the expense`() {
        val ann = Holder()
        val expense = ann.recorded(paidFrom = ann.bank)

        assertOk(ann.edit(expense, paidFrom = ann.property))

        assertCash(ann.bank, "0")
        assertThat(entries(ann.property).map { it.trnType }).containsExactly(TrnType.EXPENSE)
        assertCash(ann.property, "-100")
    }

    @Test
    fun `should choose no portfolio for a type that moves no cash between them`() {
        val ann = Holder()
        val expense = ann.recorded(paidFrom = ann.bank)

        assertOk(ann.edit(expense, paidFrom = null, type = TrnType.WITHDRAWAL))

        assertThat(payerOf(expense)).isNull()
    }

    @Test
    fun `should refuse another owner's portfolio, and answer as for one that is not there`() {
        val ann = Holder()
        val bob = Holder()
        share(bob.bank, with = ann)

        val refused = ann.record(bob.bank.id)
        val unknown = ann.record("no-such-portfolio")

        assertThat(listOf(refused.status, unknown.status)).containsOnly(400)
        assertThat(refused.contentAsString.replace(bob.bank.id, "ID"))
            .isEqualTo(unknown.contentAsString.replace("no-such-portfolio", "ID"))
        assertThat(entries(ann.property)).isEmpty()
        assertThat(entries(bob.bank)).isEmpty()
    }

    @Test
    fun `should refuse a portfolio of the owner that the user cannot change`() {
        val client = Holder()
        val adviser = Holder()
        share(client.property, with = adviser)
        assertThat(adviser.record(client.bank.id, client.property).status).isEqualTo(400)

        share(client.bank, with = adviser)
        assertThat(adviser.record(client.bank.id, client.property).status).isEqualTo(200)
        assertCash(client.bank, "-100")
    }

    @Test
    fun `should not take cash back from a portfolio that the user cannot change`() {
        val client = Holder()
        val adviser = Holder()
        val other = client.portfolio()
        val expense = client.recorded(paidFrom = client.bank)
        listOf(client.property, other).forEach { share(it, with = adviser) }

        listOf(other, client.property).forEach { payer ->
            val response = adviser.edit(expense, paidFrom = payer, portfolio = client.property)
            assertThat(response.status).`as`(response.contentAsString).isEqualTo(403)
        }

        assertThat(payerOf(expense)).isEqualTo(client.bank.id)
        assertCash(client.bank, "-100")
        assertCash(other, "0")
    }

    @Test
    fun `should forget the portfolio that pays when the expense moves to another owner`() {
        val ann = Holder()
        val bob = Holder()
        share(bob.property, with = ann)
        val expense = ann.recorded(paidFrom = ann.bank)

        assertOk(ann.move(ann.property, bob.property))

        assertThat(payerOf(expense)).isNull()
    }

    @Test
    fun `should still pay for itself after it moves to another portfolio of its owner`() {
        val ann = Holder()
        val target = ann.portfolio(fundedBy = ann.bank)
        val expense = ann.recorded(paidFrom = ann.property)

        assertOk(ann.move(ann.property, target))
        assertThat(payerOf(expense)).isEqualTo(target.id)

        assertOk(ann.edit(expense, paidFrom = null, amount = "120", portfolio = target))
        assertCash(target, "-120")
        assertCash(ann.property, "0")
        assertCash(ann.bank, "0")
    }

    @Test
    fun `should pay from the portfolio that the paying one is merged into`() {
        val ann = Holder()
        val target = ann.portfolio()
        val expense = ann.recorded(paidFrom = ann.bank)

        assertOk(ann.merge(ann.bank, target))

        assertThat(payerOf(expense)).isEqualTo(target.id)
        assertCash(target, "-100")
        assertCash(ann.property, "0")
    }
}