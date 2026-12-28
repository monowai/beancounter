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
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.TRNS_ROOT
import java.math.BigDecimal
import java.time.LocalDate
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
        val invest =
            helper.portfolio(
                PortfolioInput(code = "$name-INV", base = "USD", currency = "USD", cashPortfolioId = funding.id)
            )

        fun buy(
            amount: String,
            batch: String,
            status: TrnStatus = TrnStatus.SETTLED
        ): Trn {
            val request = TrnRequest(invest.id, listOf(input(amount, batch, status)))
            val body = helper.postTrn(request).response.contentAsString
            val saved =
                objectMapper
                    .readValue(body, TrnResponse::class.java)
                    .data.trns
                    .single()
            return trnRepository.findById(saved.id).orElseThrow()
        }

        fun edit(
            trade: Trn,
            amount: String
        ) = helper.patchTrn(invest.id, trade.id, input(amount, "ignored", TrnStatus.SETTLED))

        fun move(
            trade: Trn,
            action: String
        ) {
            mockMvc
                .perform(
                    post("$TRNS_ROOT/portfolio/${invest.id}/$action")
                        .with(jwt().jwt(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"trnIds":["${trade.id}"]}""")
                ).andExpect(status().isOk)
        }

        fun delete(trade: Trn): Collection<String> {
            val body =
                mockMvc
                    .perform(delete("$TRNS_ROOT/{trnId}", trade.id).with(jwt().jwt(token)))
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            return objectMapper.readValue(body, TrnDeleteResponse::class.java).siblings
        }

        /** The cash legs in this user's two portfolios that moved [amount]. */
        fun legs(amount: String): List<Trn> =
            trnRepository.findAll().filter {
                it.callerRef?.provider == CallerRef.AUTO_SETTLE &&
                    it.portfolio.id in setOf(invest.id, funding.id) &&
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

    @Test
    fun `should leave older cash legs alone when either of two trades of one owner may have them`() {
        val first = ann.buy("100", "file-1")
        val second = ann.buy("200", "file-2")
        unlink(ann.legs("100"))

        ann.edit(second, "220")
        assertPair(ann, "100")
        assertPair(ann, "220")
        assertThat(ann.delete(first)).isEmpty()
    }

    @Test
    fun `should refuse a cash leg posted as a plain transaction`() {
        val leg = input("100", callerId, TrnStatus.SETTLED).copy(callerRef = CallerRef(CallerRef.AUTO_SETTLE, callerId, "leg"))
        mockMvc
            .perform(
                post(TRNS_ROOT)
                    .with(jwt().jwt(ann.token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(TrnRequest(ann.invest.id, listOf(leg))))
            ).andExpect(status().isBadRequest)
    }
}
