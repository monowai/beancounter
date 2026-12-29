package com.beancounter.marketdata.trn.cash

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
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
import com.beancounter.marketdata.fx.FxRateService
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The day the cash legs of a trade move cash. It is the trade's own day, unless the owner set the
 * balance of the funding account before the trade settled: that balance still held the money.
 */
@SpringMvcDbTest
class CashLegDatesTest {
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
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUserService: Registration

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var portfolioRepository: PortfolioRepository

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    private lateinit var cash: Asset
    private lateinit var share: Asset
    private lateinit var helper: BcMvcHelper
    private lateinit var funding: Portfolio
    private lateinit var invest: Portfolio

    private val traded = LocalDate.now().minusDays(10)
    private val between = traded.plusDays(1)
    private val settles = traded.plusDays(2)

    @BeforeEach
    fun configure() {
        Mockito.`when`(fxClientService.getRates(any(), any())).thenReturn(FxResponse(FxPairResults()))
        mockAuthConfig.login(SystemUser(), systemUserService)
        val cashInput = AssetUtils.getCash(Constants.USD.code)
        cash = assetService.handle(AssetRequest(mapOf(Constants.USD.code to cashInput))).data[Constants.USD.code]!!
        share = assetService.handle(AssetRequest(AssetInput(Constants.NASDAQ.code, "AAPL"), "AAPL")).data["AAPL"]!!
        trnRepository.deleteAll()
        val name = "dates${System.nanoTime().toString().takeLast(6)}"
        helper = BcMvcHelper(mockMvc, mockAuthConfig.login(SystemUser(name, "$name@testing.com"), systemUserService))
        funding = helper.portfolio(PortfolioInput(code = "$name-CASH", base = "USD", currency = "USD"))
        invest =
            helper.portfolio(
                PortfolioInput(code = "$name-INV", base = "USD", currency = "USD", cashPortfolioId = funding.id)
            )
    }

    private fun save(
        portfolio: Portfolio,
        input: TrnInput,
        caller: BcMvcHelper = helper
    ): Trn {
        val body = caller.postTrn(TrnRequest(portfolio.id, listOf(input))).response.contentAsString
        val saved = objectMapper.readValue(body, TrnResponse::class.java).data.trns
        return trnRepository.findById(saved.single().id).orElseThrow()
    }

    private fun trade(
        type: TrnType = TrnType.BUY,
        settleDate: LocalDate? = settles
    ) = TrnInput(
        callerRef = CallerRef("TEST", "file", "row-${System.nanoTime()}"),
        assetId = share.id,
        cashAssetId = cash.id,
        trnType = type,
        quantity = BigDecimal.ONE,
        price = BigDecimal("2000"),
        tradeAmount = BigDecimal("2000"),
        tradeCurrency = "USD",
        cashCurrency = "USD",
        cashAmount = BigDecimal(if (type == TrnType.BUY) "-2000" else "2000"),
        tradeCashRate = BigDecimal.ONE,
        tradeDate = traded,
        settleDate = settleDate,
        status = TrnStatus.SETTLED
    )

    private fun balance(
        portfolio: Portfolio,
        date: LocalDate,
        status: TrnStatus = TrnStatus.SETTLED,
        caller: BcMvcHelper = helper
    ) = save(
        portfolio,
        TrnInput(
            callerRef = CallerRef("TEST", "balance", "row-${System.nanoTime()}"),
            assetId = cash.id,
            trnType = TrnType.BALANCE,
            quantity = BigDecimal("10000"),
            tradeAmount = BigDecimal("10000"),
            tradeCurrency = "USD",
            tradeDate = date,
            status = status
        ),
        caller
    )

    /** The day [trade]'s cash moves in each portfolio; the day it settles is kept on both legs. */
    private fun days(trade: Trn): Map<String, LocalDate> {
        val legs = trnRepository.findBySettlesTrnId(trade.id)
        assertThat(legs).hasSize(2)
        assertThat(legs.map { it.settleDate }).containsOnly(settles)
        return legs.associate { it.portfolio.id to it.tradeDate }
    }

    private fun both(date: LocalDate) = mapOf(invest.id to date, funding.id to date)

    @Test
    fun `should move cash on the trade date when no balance was set before it settled`() {
        balance(funding, traded.minusDays(1))
        balance(funding, settles)

        assertThat(days(save(invest, trade()))).isEqualTo(both(traded))
    }

    @Test
    fun `should move cash on the settle date when the funding balance was set before it`() {
        balance(funding, between)

        assertThat(days(save(invest, trade()))).isEqualTo(both(settles))
        assertThat(days(save(invest, trade(TrnType.SELL)))).isEqualTo(both(settles))
    }

    @Test
    fun `should count a balance set on the trade date, which is what the day closed on`() {
        balance(funding, traded)

        assertThat(days(save(invest, trade()))).isEqualTo(both(settles))
    }

    @Test
    fun `should move cash already posted to the settle date when a balance is set before it`() {
        val trade = save(invest, trade())
        assertThat(days(trade)).isEqualTo(both(traded))
        clearInvocations(cacheInvalidationProducer)

        balance(funding, between)

        assertThat(days(trade)).isEqualTo(both(settles))
        // The day the cash left is what a chart of either portfolio is wrong from.
        verify(cacheInvalidationProducer).sendTransactionEvent(funding.id, traded)
        verify(cacheInvalidationProducer).sendTransactionEvent(invest.id, traded)
    }

    @Test
    fun `should leave cash alone when a balance is only proposed`() {
        val trade = save(invest, trade())

        balance(funding, between, TrnStatus.PROPOSED)

        assertThat(days(trade)).isEqualTo(both(traded))
    }

    @Test
    fun `should keep the trade's own side with the trade when its portfolio's balance was set between`() {
        val trade = save(invest, trade())
        val split = mapOf(invest.id to traded, funding.id to settles)

        balance(funding, between)
        balance(invest, between)

        // That balance replaces the trade's debit, so it has to replace the money sent for it too.
        assertThat(days(trade)).isEqualTo(split)
        assertThat(days(save(invest, trade()))).isEqualTo(split)
    }

    @Test
    fun `should use the trade date when no settle date was given`() {
        balance(funding, between)

        val trade = save(invest, trade(settleDate = null))

        assertThat(trnRepository.findBySettlesTrnId(trade.id).map { it.tradeDate })
            .containsOnly(trnRepository.findById(trade.id).orElseThrow().settleDate ?: traded)
    }

    @Test
    fun `should change no entry in another owner's portfolio when the funder sets a balance`() {
        listOf(ShareStatus.ACTIVE, ShareStatus.REVOKED).forEach { status ->
            val name = "funder${System.nanoTime().toString().takeLast(6)}"
            val funder =
                BcMvcHelper(mockMvc, mockAuthConfig.login(SystemUser(name, "$name@testing.com"), systemUserService))
            val shared = funder.portfolio(PortfolioInput(code = "$name-CASH", base = "USD", currency = "USD"))
            val share =
                portfolioShareRepository.save(
                    PortfolioShare(
                        portfolio = shared,
                        sharedWith = invest.owner,
                        createdBy = shared.owner,
                        status = ShareStatus.ACTIVE
                    )
                )
            portfolioRepository.save(invest.copy(cashPortfolioId = shared.id))
            val trade = save(invest, trade())
            assertThat(days(trade)).isEqualTo(mapOf(invest.id to traded, shared.id to traded))
            portfolioShareRepository.save(share.apply { this.status = status })

            balance(shared, between, caller = funder)

            assertThat(days(trade)).describedAs("$status").isEqualTo(mapOf(invest.id to traded, shared.id to settles))
        }
    }
}