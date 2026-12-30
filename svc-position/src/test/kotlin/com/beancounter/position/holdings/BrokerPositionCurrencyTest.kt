package com.beancounter.position.holdings

import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.PositionRequest
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.accumulation.TradeDayRates
import com.beancounter.position.utils.TestHelpers
import com.beancounter.position.valuation.PortfolioConsolidation
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.math.BigDecimal
import java.time.LocalDate

/** A broker's positions add up portfolios that can each be kept in a currency of their own. */
class BrokerPositionCurrencyTest {
    private val inUsd = Portfolio("us", currency = USD, base = USD)
    private val inNzd = Portfolio("nz", currency = NZD, base = NZD)
    private val trns = listOf(bought(inUsd, "1"), bought(inNzd, "1.60"))
    private val trnService =
        mock<TrnService> { on { queryByBroker("broker", DateUtils.TODAY) } doReturn TrnResponse(trns) }
    private val positionService =
        mock<PositionService> {
            on { build(any(), any<PositionRequest>()) } doReturn PositionResponse(Positions(inUsd))
        }

    @Test
    fun `should take every portfolio in the currency that the broker's positions are in`() {
        BrokerPositionService(
            trnService,
            positionService,
            mock(),
            PortfolioConsolidation(mock()),
            TradeDayRates(mock(), mock())
        ).getPositions("broker", value = false)

        val asked = argumentCaptor<PositionRequest>()
        verify(positionService, times(2)).build(eq(inUsd), asked.capture())
        assertThat(asked.allValues.flatMap { it.trns })
            .hasSize(2)
            .allSatisfy {
                assertThat(it.portfolio.currency).isEqualTo(USD)
                assertThat(it.tradePortfolioRate).isEqualByComparingTo("1")
                assertThat(it.tradeBaseRate).isEqualByComparingTo("1")
            }
    }

    private fun bought(
        portfolio: Portfolio,
        rate: String
    ) = Trn(
        asset = TestHelpers.createTestAsset("AAPL", "NASDAQ"),
        portfolio = portfolio,
        trnType = TrnType.BUY,
        quantity = BigDecimal("100"),
        tradeDate = LocalDate.of(2024, 3, 4),
        tradePortfolioRate = BigDecimal(rate),
        tradeBaseRate = BigDecimal(rate)
    )
}