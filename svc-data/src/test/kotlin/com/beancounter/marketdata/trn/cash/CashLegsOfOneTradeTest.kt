package com.beancounter.marketdata.trn.cash

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnDeleteResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.cash.AutoSettleBackfill
import com.beancounter.marketdata.cash.CashAutoSettleService
import com.beancounter.marketdata.fx.FxRateService
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.settlement.TrnSettlementService
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.TRNS_ROOT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The two cash legs that settle a trade belong to that trade alone. A caller id is unique only
 * within a provider and batch, so other trades, of the same owner or another, can share it.
 */
@SpringMvcDbTest
class CashLegsOfOneTradeTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var figiProxy: FigiProxy

    @MockitoBean
    private lateinit var fxClientService: FxRateService

    @MockitoBean
    private lateinit var fxTransactions: FxTransactions

    @MockitoBean
    private lateinit var cacheInvalidationProducer: CacheInvalidationProducer

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var autoSettleService: CashAutoSettleService

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUserService: Registration

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var portfolioRepository: PortfolioRepository

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    @Autowired
    private lateinit var trnSettlementService: TrnSettlementService

    private lateinit var usdCashAsset: Asset
    private lateinit var aapl: Asset
    private lateinit var ann: Holder
    private lateinit var bob: Holder

    /** The caller id every trade here has, as the first row of any file would. */
    private val callerId = "row-1"

    /** A user whose trades in [invest] are paid for from a funding portfolio. */
    private inner class Holder(
        name: String
    ) {
        val token = mockAuthConfig.login(SystemUser(name, "$name@testing.com"), systemUserService)
        private val helper = BcMvcHelper(mockMvc, token)
        val funding = helper.portfolio(PortfolioInput(code = "$name-CASH", base = "USD", currency = "USD"))
        lateinit var saveWarnings: List<String>
        val invest =
            helper.portfolio(
                PortfolioInput(code = "$name-INV", base = "USD", currency = "USD", cashPortfolioId = funding.id)
            )
        val other =
            helper.portfolio(
                PortfolioInput(code = "$name-OTH", base = "USD", currency = "USD", cashPortfolioId = funding.id)
            )

        fun buy(
            amount: String,
            batch: String,
            status: TrnStatus = TrnStatus.SETTLED
        ): Trn {
            val request = TrnRequest(invest.id, listOf(input(amount, batch, status)))
            val body = helper.postTrn(request).response.contentAsString
            val response = objectMapper.readValue(body, TrnResponse::class.java)
            saveWarnings = response.warnings
            return trnRepository
                .findById(
                    response.data.trns
                        .single()
                        .id
                ).orElseThrow()
        }

        /** The warnings an edit of [trade] to [amount] gives. */
        fun edit(
            trade: Trn,
            amount: String,
            portfolio: Portfolio = invest
        ): List<String> {
            val body =
                helper
                    .patchTrn(
                        portfolio.id,
                        trade.id,
                        input(amount, "ignored", TrnStatus.SETTLED)
                    ).response.contentAsString
            return objectMapper.readValue(body, TrnResponse::class.java).warnings
        }

        /** The warnings a settle or unsettle of [trade] gives. */
        fun move(
            trade: Trn,
            action: String
        ): List<String> {
            val body =
                mockMvc
                    .perform(
                        post("$TRNS_ROOT/portfolio/${invest.id}/$action")
                            .with(jwt().jwt(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"trnIds":["${trade.id}"]}""")
                    ).andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            return objectMapper.readValue(body, TrnResponse::class.java).warnings
        }

        fun delete(trade: Trn): Collection<String> = deleted(trade).siblings

        fun deleted(trade: Trn): TrnDeleteResponse {
            val body =
                mockMvc
                    .perform(delete("$TRNS_ROOT/{trnId}", trade.id).with(jwt().jwt(token)))
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            return objectMapper.readValue(body, TrnDeleteResponse::class.java)
        }

        /** The cash legs in this user's two portfolios that moved [amount]. */
        fun legs(amount: String): List<Trn> =
            trnRepository.findAll().filter {
                it.callerRef?.provider == CallerRef.AUTO_SETTLE &&
                    it.portfolio.id in setOf(invest.id, other.id, funding.id) &&
                    it.tradeAmount.compareTo(BigDecimal(amount)) == 0
            }
    }

    private fun input(
        amount: String,
        batch: String,
        status: TrnStatus
    ) = TrnInput(
        callerRef = CallerRef("TEST", batch, callerId),
        assetId = aapl.id,
        cashAssetId = usdCashAsset.id,
        trnType = TrnType.BUY,
        quantity = BigDecimal.ONE,
        price = BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = "USD",
        cashCurrency = "USD",
        cashAmount = BigDecimal(amount).negate(),
        tradeCashRate = BigDecimal.ONE,
        tradeDate = LocalDate.now().minusDays(3),
        status = status
    )

    @BeforeEach
    fun configure() {
        Mockito.`when`(fxClientService.getRates(any(), any())).thenReturn(FxResponse(FxPairResults()))
        mockAuthConfig.login(SystemUser(), systemUserService)
        val cashInput = AssetUtils.getCash(Constants.USD.code)
        usdCashAsset =
            assetService.handle(AssetRequest(mapOf(Constants.USD.code to cashInput))).data[Constants.USD.code]!!
        aapl =
            assetService.handle(AssetRequest(AssetInput(Constants.NASDAQ.code, "AAPL"), "AAPL")).data["AAPL"]!!
        trnRepository.deleteAll()
        val run = System.nanoTime().toString().takeLast(6)
        ann = Holder("ann$run")
        bob = Holder("bob$run")
    }

    private fun assertPair(
        holder: Holder,
        amount: String,
        status: TrnStatus = TrnStatus.SETTLED
    ) {
        val legs = holder.legs(amount)
        assertThat(legs.map { it.portfolio.id }).containsExactlyInAnyOrder(holder.invest.id, holder.funding.id)
        assertThat(legs.map { it.status }).containsOnly(status)
    }

    @Test
    fun `should keep another owner's cash legs when a trade with the same caller id is saved and edited`() {
        bob.buy("500", "bob-file")

        val trade = ann.buy("100", "ann-file")
        assertPair(ann, "100")
        assertPair(bob, "500")

        ann.edit(trade, "120")
        assertThat(ann.legs("100")).isEmpty()
        assertPair(ann, "120")
        assertPair(bob, "500")
    }

    @Test
    fun `should settle, unsettle and delete only the cash legs of one trade`() {
        bob.buy("500", "bob-file")
        val trade = ann.buy("100", "ann-file", TrnStatus.PROPOSED)
        assertPair(ann, "100", TrnStatus.PROPOSED)

        ann.move(trade, "settle")
        assertPair(ann, "100")
        assertPair(bob, "500")

        ann.move(trade, "unsettle")
        assertPair(ann, "100", TrnStatus.PROPOSED)
        assertPair(bob, "500")

        val legs = ann.legs("100").map { it.id }
        assertThat(ann.delete(trade)).containsExactlyInAnyOrderElementsOf(legs)
        assertPair(bob, "500")
    }

    @Test
    fun `should keep the cash legs of each trade of two files in one portfolio`() {
        val first = ann.buy("100", "file-1")
        val second = ann.buy("200", "file-2")
        assertPair(ann, "100")
        assertPair(ann, "200")

        ann.move(first, "unsettle")
        assertPair(ann, "100", TrnStatus.PROPOSED)
        assertPair(ann, "200")

        ann.edit(second, "220")
        assertPair(ann, "100", TrnStatus.PROPOSED)
        assertPair(ann, "220")
        assertThat(ann.delete(first)).containsExactlyInAnyOrderElementsOf(ann.legs("100").map { it.id })
    }

    @Test
    fun `should add the missing cash legs of a trade when another trade with its caller id has some`() {
        bob.buy("500", "bob-file")
        val trade = ann.buy("100", "ann-file", TrnStatus.PROPOSED)
        trnRepository.deleteAll(ann.legs("100"))

        AutoSettleBackfill(trnRepository, autoSettleService).run()

        assertThat(trade.status).isEqualTo(TrnStatus.PROPOSED)
        assertPair(ann, "100", TrnStatus.PROPOSED)
        assertPair(bob, "500")
    }

    /** As legs were stored before each named its trade. */
    private fun unlink(legs: List<Trn>) = trnRepository.saveAll(legs.onEach { it.settlesTrnId = null })

    @Test
    fun `should find older cash legs by the caller id of their owner's trade`() {
        bob.buy("500", "bob-file")
        val trade = ann.buy("100", "ann-file")
        unlink(ann.legs("100") + bob.legs("500"))

        ann.edit(trade, "120")

        assertThat(ann.legs("100")).isEmpty()
        assertPair(ann, "120")
        assertPair(bob, "500")
    }

    /** Bob's trade is gone, but not the older cash legs it had. */
    private fun bobLeavesLegs() {
        val gone = bob.buy("500", "bob-file")
        unlink(bob.legs("500"))
        trnRepository.deleteById(gone.id)
    }

    /** Ann's trades are paid for from bob's funding portfolio, which is shared with her. */
    private fun bobFundsAnn() {
        portfolioShareRepository.save(
            PortfolioShare(
                portfolio = bob.funding,
                sharedWith = ann.invest.owner,
                createdBy = bob.funding.owner,
                status = ShareStatus.ACTIVE
            )
        )
        portfolioRepository.save(ann.invest.copy(cashPortfolioId = bob.funding.id))
    }

    @Test
    fun `should leave another owner's older cash legs when their trade is gone`() {
        bobLeavesLegs()
        val trade = ann.buy("100", "ann-file")
        unlink(ann.legs("100"))

        ann.edit(trade, "120")

        assertThat(ann.legs("100")).isEmpty()
        assertPair(ann, "120")
        assertPair(bob, "500")
    }

    @Test
    fun `should leave another owner's older cash legs when a due trade settles by itself`() {
        bobLeavesLegs()
        val trade = ann.buy("100", "ann-file", TrnStatus.PROPOSED)
        unlink(ann.legs("100"))

        trnSettlementService.settle(trade.portfolio, trade)

        assertPair(ann, "100")
        assertPair(bob, "500")
    }

    @Test
    fun `should replace an older pair with a half in another owner's funding portfolio`() {
        bobFundsAnn()
        val trade = ann.buy("100", "ann-file")
        unlink(ann.legs("100") + bob.legs("100"))

        ann.edit(trade, "120")

        assertThat(ann.legs("100") + bob.legs("100")).isEmpty()
        assertThat(
            ann
                .legs("120")
                .single()
                .portfolio.id
        ).isEqualTo(ann.invest.id)
        assertThat(
            bob
                .legs("120")
                .single()
                .portfolio.id
        ).isEqualTo(bob.funding.id)
    }

    @Test
    fun `should change no cash and say so when half a pair stands beside another owner's older cash legs`() {
        bobLeavesLegs()
        bobFundsAnn()
        val trade = ann.buy("100", "ann-file", TrnStatus.PROPOSED)
        unlink(ann.legs("100") + bob.legs("100"))

        trnSettlementService.settle(trade.portfolio, trade)
        assertThat(ann.edit(trade, "120")).singleElement().asString().contains(trade.id)

        assertThat((ann.legs("100") + bob.legs("100")).map { it.status }).containsExactly(
            TrnStatus.PROPOSED,
            TrnStatus.PROPOSED
        )
        assertThat(ann.legs("120") + bob.legs("120")).isEmpty()
        assertPair(bob, "500")
    }

    /** Two trades with the same caller id of which only the second has cash legs, as an older save left them. */
    private fun onlyTheSecondHasLegs(
        first: String,
        second: String,
        status: TrnStatus
    ): Pair<Trn, Trn> {
        val trades = ann.buy(first, "file-1", status) to ann.buy(second, "file-2", status)
        trnRepository.deleteAll(trnRepository.findBySettlesTrnId(trades.first.id))
        unlink(trnRepository.findBySettlesTrnId(trades.second.id))
        return trades
    }

    @Test
    fun `should settle a trade with the older cash legs that fit it`() {
        val (_, second) = onlyTheSecondHasLegs("100", "200", TrnStatus.PROPOSED)

        ann.move(second, "settle")

        assertPair(ann, "200")
        assertThat(ann.legs("100")).isEmpty()
    }

    @Test
    fun `should edit a trade with the older cash legs that fitted it`() {
        val (first, second) = onlyTheSecondHasLegs("100", "200", TrnStatus.SETTLED)

        ann.edit(second, "220")

        assertThat(ann.legs("200")).isEmpty()
        assertPair(ann, "220")
        ann.edit(first, "120")
        assertPair(ann, "120")
        assertPair(ann, "220")
    }

    @Test
    fun `should keep the older cash legs of a trade that moved portfolio since`() {
        val trade = ann.buy("100", "ann-file")
        unlink(ann.legs("100"))
        trnRepository.save(trnRepository.findById(trade.id).orElseThrow().apply { portfolio = ann.other })

        ann.edit(trade, "100", ann.other)

        val legs = ann.legs("100")
        assertThat(legs.map { it.portfolio.id }).containsExactlyInAnyOrder(ann.other.id, ann.funding.id)
    }

    @Test
    fun `should change no cash and say so when older cash legs fit two trades`() {
        /** The one warning [act] gives, which names the trade it was done to and leaves the legs as they were. */
        fun assertDoubt(
            amount: String,
            status: TrnStatus,
            act: (Trn) -> List<String>
        ) {
            val (_, trade) = onlyTheSecondHasLegs(amount, amount, status)
            val legs = ann.legs(amount).map { it.id }

            assertThat(act(trade)).singleElement().asString().contains(trade.id)
            assertThat(ann.legs(amount).map { it.id }).containsExactlyInAnyOrderElementsOf(legs)
            assertPair(ann, amount, status)
            trnRepository.deleteAll()
        }
        assertDoubt("100", TrnStatus.PROPOSED) { ann.move(it, "settle") }
        assertDoubt("200", TrnStatus.SETTLED) { ann.move(it, "unsettle") }
        assertDoubt("300", TrnStatus.SETTLED) { ann.edit(it, "310") }
        assertDoubt("400", TrnStatus.SETTLED) { trade ->
            ann.deleted(trade).also { assertThat(it.siblings).isEmpty() }.warnings
        }
    }

    @Test
    fun `should post cash legs for a new trade beside the older ones of another`() {
        ann.buy("100", "file-1")
        unlink(ann.legs("100"))

        ann.buy("300", "file-2")

        assertPair(ann, "100")
        assertPair(ann, "300")
    }

    @Test
    fun `should keep older cash legs whose trade is gone when a new trade has its caller id`() {
        val gone = ann.buy("200", "file-1")
        unlink(ann.legs("200"))
        trnRepository.deleteById(gone.id)

        val trade = ann.buy("300", "file-2")

        assertPair(ann, "200")
        assertPair(ann, "300")
        assertThat(
            ann.saveWarnings
        ).filteredOn { it.contains("no trade") }.singleElement().asString().contains(trade.id)
    }

    @Test
    fun `should refuse a cash leg posted as a plain transaction`() {
        val leg =
            input(
                "100",
                callerId,
                TrnStatus.SETTLED
            ).copy(callerRef = CallerRef(CallerRef.AUTO_SETTLE, callerId, "leg"))
        mockMvc
            .perform(
                post(TRNS_ROOT)
                    .with(jwt().jwt(ann.token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(TrnRequest(ann.invest.id, listOf(leg))))
            ).andExpect(status().isBadRequest)
    }
}