package com.beancounter.marketdata.portfolio

import com.beancounter.auth.MockAuthConfig
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PortfolioResponse
import com.beancounter.common.contracts.PortfoliosRequest
import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.contracts.TrnDeleteResponse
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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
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
        fun post(portfolio: Portfolio): MockHttpServletResponse =
            send(post(TRNS_ROOT), TrnRequest(portfolio.id, listOf(expense(portfolio))))

        fun spend(portfolio: Portfolio): TrnResponse =
            objectMapper.readValue(post(portfolio).contentAsString, TrnResponse::class.java)

        fun read(path: String): MockHttpServletResponse =
            mockMvc.perform(get(path).with(jwt().jwt(token))).andReturn().response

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

    private fun tradeIn(saved: MockHttpServletResponse): String {
        assertThat(saved.status).`as`(saved.contentAsString).isEqualTo(200)
        return objectMapper
            .readValue(saved.contentAsString, TrnResponse::class.java)
            .data.trns
            .single()
            .id
    }

    private fun entryIdsIn(portfolio: Portfolio) =
        trnRepository.findAll().filter { it.portfolio.id == portfolio.id }.map { it.id }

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

    /** A client whose trades in [invest] are paid for from [Holder.funding], and an adviser with full access to [invest]. */
    private inner class Advised {
        val client = Holder()
        val adviser = Holder()
        val invest = client.created(client.funding.id)

        init {
            share(invest, adviser.funding.owner)
        }

        /** What an answer the adviser gets must not hold: the funding portfolio and its entries. */
        fun assertHidden(response: MockHttpServletResponse) {
            val entries = trnRepository.findAll().filter { it.portfolio.id == client.funding.id }.map { it.id }
            assertThat(response.contentAsString)
                .doesNotContain(listOf(client.funding.code, "overdraw") + entries)
        }
    }

    private fun legsOf(tradeId: String) =
        trnRepository
            .findBySettlesTrnId(tradeId)
            .associate { it.portfolio.id to "${it.trnType} ${it.status} ${it.tradeAmount.toBigInteger()}" }

    @Test
    fun `should let a trade's cash follow the owner's setting for whoever may change the trade`() {
        val advised = Advised()
        val (client, adviser, invest) = Triple(advised.client, advised.adviser, advised.invest)

        fun assertLegs(
            tradeId: String,
            terms: String
        ) = assertThat(legsOf(tradeId))
            .isEqualTo(mapOf(client.funding.id to "WITHDRAWAL $terms", invest.id to "DEPOSIT $terms"))

        fun accepted(response: MockHttpServletResponse) {
            assertThat(response.status).`as`(response.contentAsString).isEqualTo(200)
            advised.assertHidden(response)
        }
        val saved = adviser.post(invest)
        accepted(saved)
        val trade = tradeIn(saved)
        assertLegs(trade, "PROPOSED 100")

        accepted(adviser.settle(invest, listOf(trade)))
        assertLegs(trade, "SETTLED 100")
        accepted(adviser.settle(invest, listOf(trade), "unsettle"))
        assertLegs(trade, "PROPOSED 100")
        accepted(adviser.settle(invest, listOf(trade)))
        accepted(adviser.unsettle(trade))
        assertLegs(trade, "PROPOSED 100")
        accepted(adviser.edit(invest, trade, BigDecimal("50")))
        assertLegs(trade, "PROPOSED 50")

        val hidden = entryIdsIn(client.funding).single()
        val deleted = adviser.delete(trade)
        accepted(deleted)
        assertThat(deleted.contentAsString).doesNotContain(hidden)
        assertThat(entriesIn(client.funding)).isEmpty()
        // The leg in the portfolio they may change is theirs to delete or keep.
        assertThat(entriesIn(invest)).containsExactly(TrnType.DEPOSIT)
        assertDeleted(deleted, listOf(trade), entryIdsIn(invest))
        assertThat(adviser.delete(entryIdsIn(invest).single()).status).isEqualTo(200)
        assertThat(entriesIn(invest)).isEmpty()
    }

    private fun assertDeleted(
        response: MockHttpServletResponse,
        gone: List<String>,
        kept: List<String>
    ) {
        val answer = objectMapper.readValue(response.contentAsString, TrnDeleteResponse::class.java)
        assertThat(answer.data).containsExactlyInAnyOrderElementsOf(gone)
        assertThat(answer.siblings).containsExactlyInAnyOrderElementsOf(kept)
        assertThat(trnRepository.findAllById(gone)).isEmpty()
        assertThat(trnRepository.findAllById(kept)).hasSameSizeAs(kept)
    }

    @ParameterizedTest
    @EnumSource(ShareAccessLevel::class)
    fun `should delete with a trade only the cash legs the caller may view but not change`(level: ShareAccessLevel) {
        val advised = Advised()
        share(advised.client.funding, advised.adviser.funding.owner, level)
        val trade = tradeIn(advised.adviser.post(advised.invest))
        val inFunding = entryIdsIn(advised.client.funding)
        val inInvest = entryIdsIn(advised.invest) - trade

        val deleted = advised.adviser.delete(trade)

        if (level == ShareAccessLevel.FULL) {
            assertDeleted(deleted, listOf(trade), inInvest + inFunding)
        } else {
            assertDeleted(deleted, inFunding + trade, inInvest)
        }
    }

    @Test
    fun `should tell of the funding portfolio only those who can view it`() {
        val advised = Advised()

        advised.assertHidden(advised.adviser.post(advised.invest))
        assertThat(
            advised.client
                .spend(advised.invest)
                .warnings
                .single()
        ).contains(advised.client.funding.code)

        share(advised.client.funding, advised.adviser.funding.owner, ShareAccessLevel.VIEW)
        val seen = advised.adviser.post(advised.invest)
        assertThat(seen.contentAsString).contains(advised.client.funding.code)
        val trade = tradeIn(seen)
        advised.adviser.settle(advised.invest, listOf(trade))
        val legs = trnRepository.findBySettlesTrnId(trade).map { it.id }
        assertThat(legs).hasSize(2)
        assertThat(advised.adviser.unsettle(trade).contentAsString).contains(legs)
    }

    @Test
    fun `should not reach the funding portfolio itself through a portfolio it funds`() {
        val advised = Advised()
        val adviser = advised.adviser
        val funding = advised.client.funding
        val trade = tradeIn(adviser.post(advised.invest))
        val leg = entryIdsIn(funding).single()
        val before = ledger()

        val answers =
            listOf(
                adviser.read("$PORTFOLIO_ROOT/${funding.id}"),
                adviser.read("$TRNS_ROOT/portfolio/${funding.id}"),
                adviser.read("$TRNS_ROOT/$leg"),
                adviser.post(funding),
                adviser.edit(funding, leg, BigDecimal("1")),
                adviser.edit(advised.invest, leg, BigDecimal("1")),
                adviser.delete(leg),
                adviser.settle(funding, listOf(leg)),
                adviser.settle(funding, listOf(leg), "unsettle"),
                adviser.unsettle(leg)
            )
        assertThat(answers.map { it.status }).containsOnly(404)
        answers.forEach { assertThat(it.contentAsString).doesNotContain(funding.code) }
        // Asked for through the portfolio they may change, it is not there.
        adviser.settle(advised.invest, listOf(leg))
        assertThat(ledger()).isEqualTo(before)

        assertThat(adviser.settle(advised.invest, listOf(trade)).status).isEqualTo(200)
    }

    @ParameterizedTest
    @CsvSource("VIEW,403", ",404")
    fun `should not let a trade be changed by those who may not change its portfolio`(
        level: ShareAccessLevel?,
        expected: Int
    ) {
        val advised = Advised()
        val other = Holder()
        level?.let { share(advised.invest, other.funding.owner, it) }
        // Access to the funding portfolio alone does not reach the trades it pays for.
        share(advised.client.funding, other.funding.owner)
        val trade = tradeIn(advised.client.post(advised.invest))
        val before = ledger()

        val answers =
            listOf(
                other.post(advised.invest),
                other.edit(advised.invest, trade, BigDecimal("50")),
                other.settle(advised.invest, listOf(trade)),
                other.settle(advised.invest, listOf(trade), "unsettle"),
                other.unsettle(trade),
                other.delete(trade)
            )

        assertThat(answers.map { it.status }).containsOnly(expected)
        assertThat(ledger()).isEqualTo(before)
    }

    @Test
    fun `should move a trade's cash when its owner chose another funding portfolio since`() {
        val advised = Advised()
        val second = advised.client.created(null)
        val trade = tradeIn(advised.client.post(advised.invest))
        advised.client.update(advised.invest, second.id)

        assertThat(advised.adviser.settle(advised.invest, listOf(trade)).status).isEqualTo(200)

        assertThat(entriesIn(advised.client.funding)).isEmpty()
        assertThat(legsOf(trade)).containsEntry(second.id, "WITHDRAWAL SETTLED 100").hasSize(2)

        advised.client.update(advised.invest, null)
        assertThat(advised.adviser.unsettle(trade).status).isEqualTo(200)
        assertThat(legsOf(trade)).containsEntry(second.id, "WITHDRAWAL PROPOSED 100").hasSize(2)

        val legs = legsOf(trade)
        val edited = advised.adviser.edit(advised.invest, trade, BigDecimal("50"))
        assertThat(edited.status).isEqualTo(200)
        assertThat(edited.contentAsString).contains("\"warnings\":[]")
        assertThat(legsOf(trade)).isEqualTo(legs)
    }

    @Test
    fun `should keep a trade's cash legs as they are when the owner may not use the funding portfolio any more`() {
        val ann = Holder()
        val bob = Holder()
        val invest = fundedBy(ann.created(null), bob.funding.id)
        val shared = share(bob.funding, invest.owner)
        val trade = tradeIn(ann.post(invest))
        portfolioShareRepository.save(shared.copy(status = ShareStatus.REVOKED))

        val legs = legsOf(trade)

        val settled = ann.settle(invest, listOf(trade))

        assertThat(settled.status).isEqualTo(200)
        assertThat(settled.contentAsString).contains("auto-settle skipped").doesNotContain(bob.funding.code)
        assertThat(legsOf(trade)).isEqualTo(legs).hasSize(2)
    }

    @ParameterizedTest
    @ValueSource(strings = ["no trade named", "other provider"])
    fun `should ask for access to a cash entry that was not posted for the trade`(entry: String) {
        val advised = Advised()
        val adviser = advised.adviser
        val invest = advised.invest
        val (plain, linked) = List(2) { tradeIn(adviser.post(invest)) }
        trnRepository.saveAll(
            trnRepository.findBySettlesTrnId(linked).onEach {
                if (entry == "no trade named") {
                    it.settlesTrnId = null
                } else {
                    it.callerRef = CallerRef("TEST", it.callerRef!!.batch, it.callerRef!!.callerId)
                }
            }
        )
        val before = ledger()

        listOf(
            adviser.settle(invest, listOf(plain, linked)),
            adviser.edit(invest, linked, BigDecimal("50")),
            adviser.delete(linked)
        ).forEach { assertRefused(it, advised.client.funding) }
        assertThat(ledger()).isEqualTo(before)

        assertThat(advised.client.settle(invest, listOf(plain)).status).isEqualTo(200)
        assertThat(adviser.delete(plain).status).isEqualTo(200)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `should leave the owner's funding portfolio as it is when an adviser saves another field`(sent: Boolean) {
        val advised = Advised()
        val funding = advised.client.funding.id

        val response = advised.adviser.update(advised.invest, funding.takeIf { sent }, "Renamed")

        assertThat(response.status).isEqualTo(200)
        val saved = objectMapper.readValue(response.contentAsString, PortfolioResponse::class.java).data
        assertThat(saved.name).isEqualTo("Renamed")
        assertThat(saved.cashPortfolioId).isEqualTo(funding)
        assertThat(fundingOf(advised.invest)).isEqualTo(funding)
        assertThat(advised.adviser.update(advised.invest, advised.adviser.funding.id).status).isEqualTo(400)
        assertThat(fundingOf(advised.invest)).isEqualTo(funding)
    }
}