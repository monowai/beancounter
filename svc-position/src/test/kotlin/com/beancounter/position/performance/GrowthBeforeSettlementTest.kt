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
import com.beancounter.common.model.TrnStatus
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
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Shares bought for 100 by a portfolio that keeps no cash of its own. The account that pays for them does so
 * two days later, when the trade settles, and until then the portfolio owes what it bought them for.
 */
class GrowthBeforeSettlementTest {
    private val today = DateUtils().date
    private val opened = today.minusMonths(12)
    private val share = Asset(code = "SHARE", id = "SHARE-id", market = Market("US"))
    private val portfolio = Portfolio(id = "credit", code = "CREDIT", currency = USD, base = USD, owner = owner)
    private val funding = Portfolio(id = "funding", code = "FUNDING", currency = USD, base = USD, owner = owner)
    private var bought = opened
    private val settled get() = bought.plusDays(2)
    private var isPriced = true
    private var isPaid = true
    private val priceService =
        mock<PriceService> {
            on { getBulkPrices(any(), any()) } doAnswer { asked ->
                BulkPriceResponse(
                    closes =
                        asked.getArgument<BulkPriceRequest>(0).dates.associateWith { day ->
                            listOfNotNull(closeOn(LocalDate.parse(day))?.let { share.id to BigDecimal(it) }).toMap()
                        }
                )
            }
        }

    /** A new one each time, with nothing cached. */
    private fun service() =
        performanceService(
            trnService =
                mock<TrnService> {
                    on {
                        query(
                            any<Portfolio>(),
                            any()
                        )
                    } doAnswer { trnsOf(it.getArgument(0)) }
                },
            accumulator =
                Accumulator(
                    CashAccumulator(CurrencyResolver()).let {
                        TrnBehaviourFactory(listOf(BuyBehaviour(), DepositBehaviour(it), WithdrawalBehaviour(it)))
                    }
                ),
            priceService = priceService,
            fxRateService = mock(),
            tokenService = mock<TokenService> { on { bearerToken } doReturn "token" },
            cacheService = MemoryCache()
        )

    private fun closeOn(day: LocalDate) =
        when {
            day == bought && !isPriced -> null
            day <= bought -> "100"
            day < settled -> "102"
            day == settled -> "103"
            else -> "106.09"
        }

    private fun trnsOf(of: Portfolio): TrnResponse {
        val moved = if (of.id == funding.id) TrnType.WITHDRAWAL else TrnType.DEPOSIT
        val settling = listOf(trn(of, moved, usdCashBalance, settled, "100")).filter { isPaid }
        val own =
            if (of.id == funding.id) {
                trn(of, TrnType.DEPOSIT, usdCashBalance, opened.minusYears(1), "1000")
            } else {
                trn(of, TrnType.BUY, share, bought, "100")
            }
        return TrnResponse(listOf(own) + settling)
    }

    private fun trn(
        of: Portfolio,
        type: TrnType,
        asset: Asset,
        date: LocalDate,
        amount: String
    ) = Trn(
        id = "${of.id}-$type",
        trnType = type,
        asset = asset,
        quantity = if (asset == share) BigDecimal.ONE else BigDecimal(amount),
        tradeAmount = BigDecimal(amount),
        cashAmount = if (type == TrnType.BUY) BigDecimal("-$amount") else BigDecimal.ZERO,
        cashAsset = usdCashBalance.takeIf { type == TrnType.BUY },
        cashCurrency = USD,
        tradeCurrency = USD,
        tradeDate = date,
        portfolio = of,
        status = TrnStatus.SETTLED
    )

    private fun alone() =
        service()
            .calculate(portfolio, 12)
            .data.series
            .associate { it.date to it.growthOf1000 }

    private fun together(vararg portfolios: Portfolio) =
        service()
            .aggregate(portfolios.toList(), 12, USD)
            .data.series
            .associate { it.date to it.growthOf1000 }

    @Test
    fun `should start growth on the day the first purchase is paid for`() {
        // On the day of the purchase, on the day after it, and with an empty day before it.
        listOf(opened, opened.minusDays(1), opened.plusDays(40)).forEach { day ->
            bought = day

            listOf(alone(), together(portfolio)).forEach { growth ->
                if (day <= opened) assertThat(growth[opened]).describedAs("$day").isNull()
                assertThat(growth[settled]).describedAs("$day").isEqualByComparingTo("1000")
                assertThat(growth[today]).describedAs("$day").isEqualByComparingTo("1030")
            }
        }
    }

    @Test
    fun `should not know growth for as long as the purchase is not paid for`() {
        isPaid = false
        listOf(true, false).forEach { hasPrice ->
            isPriced = hasPrice

            listOf(alone(), together(portfolio)).forEach { assertThat(it.values).containsOnlyNulls() }
        }
    }

    @Test
    fun `should grow from the start together with the portfolio that pays`() {
        val growth = together(portfolio, funding)

        assertThat(growth[opened]).isEqualByComparingTo("1000")
        assertThat(growth[today]).isEqualByComparingTo("1006.09")
    }
}