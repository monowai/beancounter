package com.beancounter.marketdata.portfolio

import com.beancounter.auth.MockAuthConfig
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PortfolioResponse
import com.beancounter.common.contracts.PortfoliosRequest
import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.PORTFOLIO_ROOT
import com.beancounter.marketdata.utils.RegistrationUtils
import com.beancounter.marketdata.utils.TRNS_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The portfolio that funds another belongs to the same owner, or is shared in full with that owner. */
@SpringMvcDbTest
class FundingPortfolioTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var portfolioRepository: PortfolioRepository

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var assetService: AssetService

    private fun code() = "FP${UUID.randomUUID().toString().take(8)}".uppercase()

    private inner class Holder {
        private val token = RegistrationUtils.registerUser(mockMvc, mockAuthConfig.getUserToken(SystemUser()))
        private val helper = BcMvcHelper(mockMvc, token)
        val funding = helper.portfolio(PortfolioInput(code()))

        fun create(
            fundingId: String?,
            code: String = code()
        ): MockHttpServletResponse =
            send(post(PORTFOLIO_ROOT), PortfoliosRequest(listOf(PortfolioInput(code, cashPortfolioId = fundingId))))

        fun created(fundingId: String?): Portfolio {
            val response = create(fundingId)
            assertThat(response.status).isEqualTo(200)
            return objectMapper.readValue(response.contentAsString, PortfoliosResponse::class.java).data.single()
        }

        fun update(
            portfolio: Portfolio,
            fundingId: String?,
            name: String = portfolio.name
        ): MockHttpServletResponse =
            send(
                patch("$PORTFOLIO_ROOT/{id}", portfolio.id),
                PortfolioInput(portfolio.code, name, cashPortfolioId = fundingId)
            )

        fun has(code: String) = BcMvcHelper.portfolios(mockMvc, token).any { it.code == code }

        /** Records an expense of 100 in [portfolio]. */
        fun spend(portfolio: Portfolio): TrnResponse {
            val body = helper.postTrn(TrnRequest(portfolio.id, listOf(expense(portfolio)))).response.contentAsString
            return objectMapper.readValue(body, TrnResponse::class.java)
        }

        /** Makes the expense [trnId] in [portfolio] one of [amount]. */
        fun edit(
            portfolio: Portfolio,
            trnId: String,
            amount: BigDecimal
        ): MockHttpServletResponse =
            send(patch("$TRNS_ROOT/{portfolioId}/{trnId}", portfolio.id, trnId), expense(portfolio, amount))

        fun delete(trnId: String): MockHttpServletResponse =
            mockMvc.perform(delete("$TRNS_ROOT/{trnId}", trnId).with(jwt().jwt(token))).andReturn().response

        private fun expense(
            portfolio: Portfolio,
            amount: BigDecimal = BigDecimal("100")
        ): TrnInput {
            val cash = assetService.handle(AssetRequest(mapOf(USD.code to AssetUtils.getCash(USD.code)))).data
            val usd = cash.getValue(USD.code)
            return TrnInput(
                callerRef = CallerRef("TEST", portfolio.id, UUID.randomUUID().toString()),
                assetId = usd.id,
                cashAssetId = usd.id,
                trnType = TrnType.EXPENSE,
                quantity = BigDecimal.ONE,
                price = amount,
                tradeAmount = amount,
                cashAmount = amount.negate(),
                tradeCurrency = USD.code,
                cashCurrency = USD.code,
                tradeDate = LocalDate.of(2026, 1, 5)
            )
        }

        fun settle(
            portfolio: Portfolio,
            trnIds: List<String>,
            action: String = "settle"
        ): MockHttpServletResponse =
            send(post("$TRNS_ROOT/portfolio/{id}/{action}", portfolio.id, action), mapOf("trnIds" to trnIds))

        fun unsettle(trnId: String): MockHttpServletResponse =
            send(patch("$TRNS_ROOT/{id}/status", trnId), mapOf("status" to "PROPOSED"))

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
        with: SystemUser,
        level: ShareAccessLevel = ShareAccessLevel.FULL,
        status: ShareStatus = ShareStatus.ACTIVE
    ) = portfolioShareRepository.save(
        PortfolioShare(
            portfolio = portfolio,
            sharedWith = with,
            createdBy = portfolio.owner,
            accessLevel = level,
            status = status
        )
    )

    private fun fundingOf(portfolio: Portfolio) = portfolioRepository.findById(portfolio.id).get().cashPortfolioId

    /** [portfolio] as one saved before its funding portfolio was checked. */
    private fun fundedBy(
        portfolio: Portfolio,
        fundingId: String
    ): Portfolio = portfolioRepository.save(portfolio.copy(cashPortfolioId = fundingId))

    private fun statuses() = trnRepository.findAll().associate { it.id to it.status }

    private fun ledger() =
        trnRepository.findAll().associate {
            it.id to
                Triple(
                    it.portfolio.id,
                    it.status,
                    it.tradeAmount.toPlainString()
                )
        }

    private fun assertRefused(
        response: MockHttpServletResponse,
        hidden: Portfolio
    ) {
        assertThat(response.status).`as`(response.contentAsString).isEqualTo(403)
        assertThat(response.contentAsString).doesNotContain(hidden.code)
    }

    private fun entriesIn(portfolio: Portfolio) =
        trnRepository.findAll().filter { it.portfolio.id == portfolio.id }.map { it.trnType }

    @Test
    fun `should accept a funding portfolio of the owner on create and update, and clear it`() {
        val ann = Holder()
        val invest = ann.created(ann.funding.id)
        assertThat(fundingOf(invest)).isEqualTo(ann.funding.id)

        assertThat(ann.update(invest, null).status).isEqualTo(200)
        assertThat(fundingOf(invest)).isNull()

        assertThat(ann.update(invest, ann.funding.id).status).isEqualTo(200)
        assertThat(fundingOf(invest)).isEqualTo(ann.funding.id)
    }

    @Test
    fun `should check that a funding portfolio belongs to the owner`() {
        val ann = Holder()
        val bob = Holder()
        val code = code()

        assertThat(ann.create(bob.funding.id, code).status).isEqualTo(400)
        assertThat(ann.has(code)).isFalse()

        val invest = ann.created(ann.funding.id)
        assertThat(ann.update(invest, bob.funding.id).status).isEqualTo(400)
        assertThat(fundingOf(invest)).isEqualTo(ann.funding.id)
    }

    @Test
    fun `should answer the same for a funding portfolio that is not there`() {
        val ann = Holder()
        val bob = Holder()

        val unknown = ann.create("no-such-portfolio")
        val refused = ann.create(bob.funding.id)

        assertThat(listOf(unknown.status, refused.status)).containsOnly(400)
        assertThat(unknown.contentAsString.replace("no-such-portfolio", "ID"))
            .isEqualTo(refused.contentAsString.replace(bob.funding.id, "ID"))
    }

    @ParameterizedTest
    @CsvSource("FULL,ACTIVE,200", "VIEW,ACTIVE,400", "FULL,REVOKED,400")
    fun `should accept a funding portfolio only when it is shared in full with the owner`(
        level: ShareAccessLevel,
        status: ShareStatus,
        expected: Int
    ) {
        val ann = Holder()
        val bob = Holder()
        share(bob.funding, ann.funding.owner, level, status)

        assertThat(ann.create(bob.funding.id).status).isEqualTo(expected)
    }

    @Test
    fun `should refuse a funding portfolio until it is shared with the owner`() {
        val ann = Holder()
        val bob = Holder()
        assertThat(ann.create(bob.funding.id).status).isEqualTo(400)

        share(bob.funding, ann.funding.owner)

        assertThat(ann.create(bob.funding.id).status).isEqualTo(200)
    }

    @Test
    fun `should check a funding portfolio for both the owner and the user who sets it`() {
        val client = Holder()
        val adviser = Holder()
        val invest = client.created(null)
        share(invest, adviser.funding.owner)

        assertThat(adviser.update(invest, adviser.funding.id).status).isEqualTo(400)
        assertThat(adviser.update(invest, client.funding.id).status).isEqualTo(400)

        share(client.funding, adviser.funding.owner)
        assertThat(adviser.update(invest, client.funding.id).status).isEqualTo(200)
        assertThat(fundingOf(invest)).isEqualTo(client.funding.id)
    }

    @Test
    fun `should keep a funding portfolio as it was when another field is saved`() {
        val ann = Holder()
        val invest = fundedBy(ann.created(null), Holder().funding.id)

        val response = ann.update(invest, invest.cashPortfolioId, "Renamed")

        assertThat(response.status).isEqualTo(200)
        val saved = objectMapper.readValue(response.contentAsString, PortfolioResponse::class.java).data
        assertThat(saved.name).isEqualTo("Renamed")
        assertThat(saved.cashPortfolioId).isEqualTo(invest.cashPortfolioId)
    }

    @Test
    fun `should post no cash legs when the funding portfolio is not the owner's to use`() {
        val ann = Holder()
        val bob = Holder()
        val invest = fundedBy(ann.created(null), bob.funding.id)

        val saved = ann.spend(invest)

        assertThat(saved.warnings)
            .containsExactly("Cash portfolio ${bob.funding.id} not found; auto-settle skipped")
        assertThat(entriesIn(bob.funding)).isEmpty()
        assertThat(entriesIn(invest)).containsExactly(TrnType.EXPENSE)
    }

    @Test
    fun `should post cash legs to a funding portfolio shared in full with the owner`() {
        val ann = Holder()
        val bob = Holder()
        val invest = fundedBy(ann.created(null), bob.funding.id)
        share(bob.funding, invest.owner)

        ann.spend(invest)

        assertThat(entriesIn(bob.funding)).containsExactly(TrnType.WITHDRAWAL)
        assertThat(entriesIn(invest)).containsExactlyInAnyOrder(TrnType.EXPENSE, TrnType.DEPOSIT)
    }

    @Test
    fun `should settle and unsettle a trade only while every portfolio with its cash may be changed`() {
        val ann = Holder()
        val bob = Holder()
        val invest = fundedBy(ann.created(null), bob.funding.id)
        val shared = share(bob.funding, invest.owner)
        val (first, second) =
            List(2) {
                ann
                    .spend(invest)
                    .data.trns
                    .single()
                    .id
            }
        assertThat(ann.settle(invest, listOf(first)).status).isEqualTo(200)
        val before = statuses()

        portfolioShareRepository.save(shared.copy(status = ShareStatus.REVOKED))

        listOf(
            ann.unsettle(first),
            ann.settle(invest, listOf(first), "unsettle"),
            ann.settle(invest, listOf(second))
        ).forEach { assertRefused(it, bob.funding) }
        assertThat(statuses()).isEqualTo(before)

        portfolioShareRepository.save(shared.copy(status = ShareStatus.ACTIVE))
        assertThat(ann.settle(invest, listOf(second)).status).isEqualTo(200)
        assertThat(ann.unsettle(first).status).isEqualTo(200)
    }

    @Test
    fun `should edit and delete a trade only while every portfolio with its cash may be changed`() {
        val ann = Holder()
        val bob = Holder()
        val invest = fundedBy(ann.created(null), bob.funding.id)
        val shared = share(bob.funding, invest.owner)
        val trade =
            ann
                .spend(invest)
                .data.trns
                .single()
                .id
        val before = ledger()

        portfolioShareRepository.save(shared.copy(status = ShareStatus.REVOKED))

        assertRefused(ann.edit(invest, trade, BigDecimal("50")), bob.funding)
        assertRefused(ann.delete(trade), bob.funding)
        assertThat(ledger()).isEqualTo(before)

        portfolioShareRepository.save(shared.copy(status = ShareStatus.ACTIVE))
        assertThat(ann.edit(invest, trade, BigDecimal("50")).status).isEqualTo(200)
        assertThat(entriesIn(bob.funding)).containsExactly(TrnType.WITHDRAWAL)
        assertThat(ann.delete(trade).status).isEqualTo(200)
    }

    @Test
    fun `should post cash for an edited trade only to a portfolio the editor may change`() {
        val client = Holder()
        val adviser = Holder()
        val unfunded = client.created(null)
        val trade =
            client
                .spend(unfunded)
                .data.trns
                .single()
                .id
        val invest = fundedBy(unfunded, client.funding.id)
        share(invest, adviser.funding.owner)
        val before = ledger()

        assertRefused(adviser.edit(invest, trade, BigDecimal("50")), client.funding)
        assertThat(ledger()).isEqualTo(before)

        assertThat(client.edit(invest, trade, BigDecimal("50")).status).isEqualTo(200)
        assertThat(entriesIn(client.funding)).containsExactly(TrnType.WITHDRAWAL)
    }
}