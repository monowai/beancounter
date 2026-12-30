package com.beancounter.marketdata.trn.settlement

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.FxService
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.NZD
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.trn.TrnChangeEffects
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Someone in a time zone ahead records a trade on their own date: the clock here is a day behind. */
@SpringMvcDbTest
class MissingRatesServiceTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var trnChangeEffects: TrnChangeEffects

    private val tradeDate = LocalDate.of(2026, 3, 2)
    private val fxService: FxService = mock()
    private lateinit var portfolio: Portfolio
    private lateinit var shares: Asset

    @BeforeEach
    fun configure() {
        val token = mockAuthConfig.getUserToken(SystemUser(email = "${UUID.randomUUID()}@testing.com"))
        val helper = BcMvcHelper(mockMvc, token).also { it.registerUser() }
        val code = "MR${UUID.randomUUID().toString().take(8)}".uppercase()
        portfolio = helper.portfolio(PortfolioInput(code, currency = NZD.code, base = NZD.code))
        shares =
            helper.asset(
                AssetRequest(AssetInput.toRealEstate(USD, code, code, portfolio.owner.id))
            )
    }

    /** Settled on the owner's date, when no rate for it could be asked for. */
    private fun recorded(): Trn =
        Trn(
            id = UUID.randomUUID().toString().take(12),
            trnType = TrnType.BUY,
            tradeDate = tradeDate,
            asset = shares,
            quantity = BigDecimal.TEN,
            callerRef = CallerRef("TEST", portfolio.id, UUID.randomUUID().toString()),
            price = BigDecimal(100),
            tradeAmount = BigDecimal(1000),
            tradeCurrency = USD,
            tradeBaseRate = BigDecimal.ZERO,
            tradePortfolioRate = BigDecimal.ZERO,
            portfolio = portfolio,
            status = TrnStatus.SETTLED
        ).also(trnRepository::save)

    private fun fillOn(today: LocalDate) = serviceOn(today).fill()

    private fun serviceOn(today: LocalDate): MissingRatesService {
        val clock = mock<DateUtils> { on { date } doReturn today }
        return MissingRatesService(trnRepository, FxTransactions(fxService, clock), trnChangeEffects, clock)
    }

    private fun stubRate() {
        whenever(fxService.getRates(any(), any())).doReturn(
            FxResponse(FxPairResults(mapOf(pair() to FxRate(USD, NZD, BigDecimal("1.60"), tradeDate))))
        )
    }

    private fun Trn.stored(): Trn = trnRepository.findById(id).get()

    @Test
    fun `should give a transaction dated ahead of the clock its rate once there is one`() {
        val trn = recorded()
        stubRate()

        fillOn(tradeDate.minusDays(1))
        assertThat(trn.stored().tradePortfolioRate).isEqualByComparingTo("0")

        fillOn(tradeDate)
        assertThat(trn.stored().tradePortfolioRate).isEqualByComparingTo("1.60")
        assertThat(trn.stored().tradeBaseRate).isEqualByComparingTo("1.60")
    }

    @Test
    fun `should look at the last ten days alone when it looks for recent ones`() {
        val trn = recorded()
        stubRate()

        serviceOn(tradeDate.plusDays(DateUtils.MAX_CARRIED_DAYS + 1)).fillRecent()
        assertThat(trn.stored().tradePortfolioRate).isEqualByComparingTo("0")

        serviceOn(tradeDate.plusDays(DateUtils.MAX_CARRIED_DAYS)).fillRecent()
        assertThat(trn.stored().tradePortfolioRate).isEqualByComparingTo("1.60")
    }

    @Test
    fun `should leave a transaction without a rate as it is when there still is none`() {
        val trn = recorded()
        whenever(fxService.getRates(any(), any())).doThrow(IllegalStateException("no rates"))

        fillOn(tradeDate)

        assertThat(trn.stored().tradePortfolioRate).isEqualByComparingTo("0")
    }

    @Test
    fun `should ask once in a run for a rate that several transactions of a day are without`() {
        repeat(3) { recorded() }
        whenever(fxService.getRates(any(), any())).doThrow(IllegalStateException("no rates"))
        val service = serviceOn(tradeDate)

        service.fill(tradeDate)
        verify(fxService, times(1)).getRates(any(), any())

        // Another run asks again.
        service.fill(tradeDate)
        verify(fxService, times(2)).getRates(any(), any())
    }

    private fun pair() = IsoCurrencyPair(USD.code, NZD.code)
}