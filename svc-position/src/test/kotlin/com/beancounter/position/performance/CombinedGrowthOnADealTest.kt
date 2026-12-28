package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.Constants.Companion.usdCashBalance
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.BuyBehaviour
import com.beancounter.position.accumulation.CashAccumulator
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/** One portfolio buys from its own cash on the day another is paid into. */
class CombinedGrowthOnADealTest {
    private val today = DateUtils().date
    private val dealt = today.minusMonths(6).withDayOfMonth(17)
    private val buyer = Portfolio(id = "buyer", code = "BUYER", currency = USD, base = USD, owner = owner)
    private val saver = Portfolio(id = "saver", code = "SAVER", currency = USD, base = USD, owner = owner)
    private val shares = Asset(code = "AAA", id = "AAA-id", market = Market("US"))
    private val entries =
        listOf(
            entry(TrnType.DEPOSIT, usdCashBalance, today.minusMonths(12), buyer),
            entry(TrnType.BUY, shares, dealt, buyer),
            entry(TrnType.DEPOSIT, usdCashBalance, dealt, saver)
        )

    @Test
    fun `should count what a deal gained on its day to all the money that day`() {
        val series = service().aggregate(listOf(buyer, saver), 12, USD).data.series

        // Shares bought for 1,000 close at 1,500 on the day another 1,000 is paid in: 2,500 on 2,000.
        assertThat(series.last().growthOf1000).isEqualByComparingTo("1250")
    }

    private fun service() =
        performanceService(
            trnService =
                mock<TrnService> {
                    on { query(any<Portfolio>(), any()) } doAnswer { asked ->
                        TrnResponse(entries.filter { it.portfolio == asked.getArgument<Portfolio>(0) })
                    }
                },
            accumulator =
                Accumulator(
                    CashAccumulator(CurrencyResolver()).let {
                        TrnBehaviourFactory(listOf(BuyBehaviour(), DepositBehaviour(it), WithdrawalBehaviour(it)))
                    }
                ),
            priceService =
                mock<PriceService> {
                    on { getBulkPrices(any(), any()) } doAnswer { asked ->
                        val dates = asked.getArgument<BulkPriceRequest>(0).dates
                        BulkPriceResponse(
                            dates.associateWith {
                                listOf(MarketData(shares, LocalDate.parse(it), close = BigDecimal("150")))
                            }
                        )
                    }
                },
            fxRateService = mock(),
            tokenService = mock<TokenService> { on { bearerToken } doAnswer { "token" } }
        )

    /** A deposit of 1,000, or ten shares bought for it. */
    private fun entry(
        type: TrnType,
        asset: Asset,
        date: LocalDate,
        portfolio: Portfolio
    ): Trn {
        val amount = BigDecimal("1000")
        val isDeposit = type == TrnType.DEPOSIT
        return Trn(
            trnType = type,
            asset = asset,
            tradeDate = date,
            quantity = if (isDeposit) amount else BigDecimal.TEN,
            tradeAmount = amount,
            tradeCurrency = USD,
            cashAsset = usdCashBalance,
            cashCurrency = USD,
            cashAmount = if (isDeposit) amount else amount.negate(),
            tradeCashRate = BigDecimal.ONE,
            portfolio = portfolio
        )
    }
}