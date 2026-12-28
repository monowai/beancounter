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
import com.beancounter.position.accumulation.CostAdjustBehaviour
import com.beancounter.position.accumulation.CurrencyResolver
import com.beancounter.position.accumulation.DepositBehaviour
import com.beancounter.position.accumulation.TrnBehaviourFactory
import com.beancounter.position.accumulation.WithdrawalBehaviour
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Two holdings bought for 1,000 each, the second worth twice that from the day of a deposit, on which the
 * first has no price. A day with a flow has to be valued (GIPS 2.A.21 and 2.A.23), so there growth takes
 * the first at its own last known price.
 */
class GrowthWithoutAPriceTest {
    private val today = DateUtils().date
    private val opened = today.minusMonths(12)
    private val paidIn = today.minusMonths(6).withDayOfMonth(17)
    private val still = Asset(code = "STILL", id = "STILL-id", market = Market("US"))
    private val doubled = Asset(code = "DOUBLED", id = "DOUBLED-id", market = Market("US"))
    private val portfolio = Portfolio(id = "gap", code = "GAP", currency = USD, base = USD, owner = owner)
    private val trns =
        listOf(
            trn(TrnType.DEPOSIT, usdCashBalance, opened, "2000"),
            trn(TrnType.BUY, still, opened, "1000"),
            trn(TrnType.BUY, doubled, opened, "1000"),
            trn(TrnType.DEPOSIT, usdCashBalance, paidIn, "1000")
        )

    @Test
    fun `should grow over a deposit by the last known price of a holding that has none that day`() {
        val series = service(unpricedOn = { it == paidIn }).calculate(portfolio, 12).data.series

        assertThat(series.last().growthOf1000).isEqualByComparingTo("1500")
        assertThat(series.single { it.date == paidIn }.marketValue).isNull()
        assertThat(series.single { it.date == paidIn }.growthOf1000).isNull()
    }

    @Test
    fun `should grow the combined portfolios by it too`() {
        val service = service(unpricedOn = { it == paidIn })

        val series = service.aggregate(listOf(portfolio), 12, USD).data.series

        assertThat(series.last().growthOf1000).isEqualByComparingTo("1500")
        assertThat(series.single { it.date == paidIn }.marketValue).isNull()
    }

    @Test
    fun `should not know the growth of a holding that never had a price`() {
        val series = service(unpricedOn = { true }).calculate(portfolio, 12).data.series

        assertThat(series.map { it.growthOf1000 }).containsOnlyNulls()
    }

    @Test
    fun `should not move growth when the cost of a holding without a price is adjusted`() {
        val adjusted = trns + trn(TrnType.COST_ADJUST, still, paidIn, "-400").copy(quantity = BigDecimal.ZERO)

        val growth =
            listOf(trns, adjusted).map { entries ->
                service(unpricedOn = { it == paidIn }, entries).calculate(portfolio, 12).data.series.map {
                    it.date to it.growthOf1000
                }
            }

        assertThat(growth.last()).isEqualTo(growth.first())
    }

    private fun service(
        unpricedOn: (LocalDate) -> Boolean,
        entries: List<Trn> = trns
    ) = performanceService(
        trnService = mock<TrnService> { on { query(any<Portfolio>(), any()) } doReturn TrnResponse(entries) },
        accumulator =
            Accumulator(
                CashAccumulator(CurrencyResolver()).let {
                    TrnBehaviourFactory(
                        listOf(
                            BuyBehaviour(),
                            CostAdjustBehaviour(),
                            DepositBehaviour(it),
                            WithdrawalBehaviour(it)
                        )
                    )
                }
            ),
        priceService =
            mock<PriceService> {
                on { getBulkPrices(any(), any()) } doAnswer { asked ->
                    val dates = asked.getArgument<BulkPriceRequest>(0).dates.map(LocalDate::parse)
                    BulkPriceResponse(dates.associate { "$it" to closesOn(it, unpricedOn(it)) })
                }
            },
        fxRateService = mock(),
        tokenService = mock<TokenService> { on { bearerToken } doReturn "token" }
    )

    private fun closesOn(
        date: LocalDate,
        unpriced: Boolean
    ): List<MarketData> {
        val close = MarketData(doubled, date, close = BigDecimal(if (date < paidIn) "100" else "200"))
        return if (unpriced) listOf(close) else listOf(close, MarketData(still, date, close = BigDecimal("100")))
    }

    /** Ten units for [amount], or that much cash. */
    private fun trn(
        type: TrnType,
        asset: Asset,
        date: LocalDate,
        amount: String
    ) = Trn(
        trnType = type,
        asset = asset,
        tradeDate = date,
        quantity = if (type == TrnType.BUY) BigDecimal.TEN else BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = USD,
        cashAsset = usdCashBalance,
        cashCurrency = USD,
        cashAmount = if (type == TrnType.BUY) BigDecimal(amount).negate() else BigDecimal(amount),
        tradeCashRate = BigDecimal.ONE,
        portfolio = portfolio
    )
}