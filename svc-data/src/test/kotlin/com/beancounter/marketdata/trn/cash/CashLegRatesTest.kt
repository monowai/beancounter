package com.beancounter.marketdata.trn.cash

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.FxRate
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
import com.beancounter.marketdata.fx.FxRateService
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.time.LocalDate

/** The rate a cash leg moves its cash at is that of the day it moves, in the currency of the portfolio it is in. */
@SpringMvcDbTest
class CashLegRatesTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var figiProxy: FigiProxy

    @MockitoBean
    private lateinit var fxClientService: FxRateService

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
        Mockito.`when`(fxClientService.getRates(any(), any())).thenAnswer {
            val request = it.getArgument<FxRequest>(0)
            val rate = rates[LocalDate.parse(request.rateDate)]
            FxResponse(
                FxPairResults(
                    request.pairs
                        .filter { rate != null }
                        .associateWith { FxRate(Constants.USD, Constants.NZD, BigDecimal(rate)) }
                )
            )
        }
        mockAuthConfig.login(SystemUser(), systemUserService)
        val cashInput = AssetUtils.getCash(Constants.USD.code)
        cash = assetService.handle(AssetRequest(mapOf(Constants.USD.code to cashInput))).data[Constants.USD.code]!!
        share = assetService.handle(AssetRequest(AssetInput(Constants.NASDAQ.code, "AAPL"), "AAPL")).data["AAPL"]!!
        trnRepository.deleteAll()
        val name = "dates${System.nanoTime().toString().takeLast(6)}"
        helper = BcMvcHelper(mockMvc, mockAuthConfig.login(SystemUser(name, "$name@testing.com"), systemUserService))
        funding = helper.portfolio(PortfolioInput(code = "$name-CASH", base = "NZD", currency = "NZD"))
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

    private var rates = mapOf(traded to "1.50", between to "1.55", settles to "1.60")

    /** The rate of [trade]'s leg in the funding portfolio, on the day it settles. */
    private fun rate(trade: Trn): BigDecimal {
        val leg = trnRepository.findBySettlesTrnId(trade.id).single { it.portfolio.id == funding.id }
        assertThat(leg.tradeDate).isEqualTo(settles)
        assertThat(leg.tradeBaseRate).isEqualByComparingTo(leg.tradePortfolioRate)
        return leg.tradePortfolioRate
    }

    @Test
    fun `should take the rate of the day the money moves, whenever the balance is recorded`() {
        val before = save(invest, trade())
        balance(funding, between)

        assertThat(rate(before)).isEqualByComparingTo("1.60")
        assertThat(rate(save(invest, trade()))).isEqualByComparingTo("1.60")
    }

    @Test
    fun `should save a trade whose cash moves on a day without a rate, and not know what that came to`() {
        rates = rates - settles
        val before = save(invest, trade())
        balance(funding, between)

        assertThat(rate(before)).isEqualByComparingTo("0")
        assertThat(rate(save(invest, trade()))).isEqualByComparingTo("0")
    }
}