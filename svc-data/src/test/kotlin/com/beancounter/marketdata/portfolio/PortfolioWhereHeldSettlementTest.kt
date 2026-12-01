package com.beancounter.marketdata.portfolio

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.PORTFOLIO_ROOT
import com.beancounter.marketdata.utils.RegistrationUtils.registerUser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A private bank account is often only ever the settlement side of other trns (salary,
 * trade proceeds, withdrawals). It is held wherever it settles; generic currency cash is not.
 */
@SpringMvcDbTest
class PortfolioWhereHeldSettlementTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val mockAuthConfig: MockAuthConfig,
    @Autowired private val portfolioHolders: PortfolioHolders,
    @Autowired private val portfolioRepository: PortfolioRepository
) {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var fxTransactions: FxTransactions

    private val tradeDate = LocalDate.of(2024, 1, 10)
    private val suffix = UUID.randomUUID().toString().substring(0, 8)

    private lateinit var owner: BcMvcHelper
    private lateinit var stranger: BcMvcHelper
    private lateinit var portfolio: Portfolio
    private lateinit var equity: Asset
    private lateinit var account: Asset

    @BeforeEach
    fun setup() {
        owner = helperFor("owner$suffix")
        stranger = helperFor("stranger$suffix")
        portfolio = owner.portfolio(PortfolioInput("WHS$suffix", "WHS", currency = USD.code))
        equity = owner.asset(AssetRequest(AssetUtils.getAssetInput(NASDAQ.code, "WHS$suffix")))
        account = owner.asset(AssetRequest(AssetInput.toAccount(USD, "BANK$suffix", "bank", owner = "")))
    }

    @Test
    fun `a private bank account used only to settle a trn is held by that portfolio`() {
        buy(portfolio, settledBy = account)

        assertThat(holders(account, tradeDate.plusDays(1))).containsExactly(portfolio.id)
    }

    @Test
    fun `a settlement dated after asAt does not make the account held`() {
        buy(portfolio, settledBy = account)

        assertThat(holders(account, tradeDate.minusDays(1))).isEmpty()
    }

    @Test
    fun `an inactive portfolio does not hold the account it settled into`() {
        buy(portfolio, settledBy = account)
        portfolioRepository.save(portfolioRepository.findById(portfolio.id).orElseThrow().copy(active = false))

        assertThat(holders(account, tradeDate.plusDays(1))).isEmpty()
    }

    @Test
    fun `the caller only sees the settling portfolios they can view`() {
        buy(portfolio, settledBy = account)

        assertThat(holdersFor(owner, account)).containsExactly(portfolio.id)
        assertThat(holdersFor(stranger, account)).isEmpty()
    }

    @Test
    fun `generic currency cash used only to settle a trn is not held by that portfolio`() {
        val usdCash = owner.asset(AssetRequest(AssetUtils.getCash(USD.code)))
        buy(portfolio, settledBy = usdCash)

        assertThat(holders(usdCash, tradeDate.plusDays(1))).doesNotContain(portfolio.id)
    }

    @Test
    fun `an equity is held by the portfolio that bought it`() {
        buy(portfolio, settledBy = account)

        assertThat(holders(equity, tradeDate.plusDays(1))).containsExactly(portfolio.id)
        assertThat(holders(equity, tradeDate.minusDays(1))).isEmpty()
    }

    private fun helperFor(id: String): BcMvcHelper =
        BcMvcHelper(
            mockMvc,
            registerUser(
                mockMvc,
                mockAuthConfig.getUserToken(SystemUser(id = id, email = "$id@testing.com", auth0 = id))
            )
        )

    private fun buy(
        into: Portfolio,
        settledBy: Asset
    ) {
        owner.postTrn(
            TrnRequest(
                into.id,
                listOf(
                    TrnInput(
                        CallerRef(batch = "0", callerId = UUID.randomUUID().toString()),
                        equity.id,
                        cashAssetId = settledBy.id,
                        trnType = TrnType.BUY,
                        quantity = BigDecimal.TEN,
                        price = BigDecimal.TEN,
                        tradeCurrency = USD.code,
                        cashCurrency = USD.code,
                        tradeDate = tradeDate,
                        status = TrnStatus.SETTLED
                    )
                )
            )
        )
    }

    private fun holders(
        asset: Asset,
        asAt: LocalDate
    ): List<String> = portfolioHolders.findWhereHeld(asset.id, asAt).data.map { it.id }

    private fun holdersFor(
        caller: BcMvcHelper,
        asset: Asset
    ): List<String> {
        val result =
            mockMvc
                .perform(
                    get("$PORTFOLIO_ROOT/asset/{assetId}", asset.id)
                        .param("asAt", tradeDate.plusDays(1).toString())
                        .with(jwt().jwt(caller.token))
                        .contentType(MediaType.APPLICATION_JSON)
                ).andExpect(status().isOk)
                .andReturn()
        return objectMapper
            .readValue(result.response.contentAsString, PortfoliosResponse::class.java)
            .data
            .map { it.id }
    }
}