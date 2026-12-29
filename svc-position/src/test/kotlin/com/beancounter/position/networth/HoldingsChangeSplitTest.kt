package com.beancounter.position.networth

import com.beancounter.auth.TokenService
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.PriceData
import com.beancounter.common.model.QuantityValues
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import com.beancounter.position.utils.TestHelpers
import com.beancounter.position.valuation.PortfolioConsolidation
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/** 10 shares bought at 100 in each of two portfolios, split into 20 three days ago, and worth 52 each today. */
class HoldingsChangeSplitTest {
    private val today = LocalDate.of(2024, 5, 15)
    private val split = SplitEvent(today.minusDays(3), BigDecimal("2"))
    private val share = TestHelpers.createTestAsset("SHARE", "US")
    private val asked = mutableListOf<PriceRequest>()
    private val priceService =
        mock<PriceService> {
            on { getPrices(any(), any()) } doAnswer { call ->
                val request = call.getArgument<PriceRequest>(0).also(asked::add)
                val factor = request.splits[share.id]?.singleOrNull()?.factor ?: BigDecimal.ONE
                PriceResponse(
                    listOf(MarketData(share, split.date.minusDays(1), close = BigDecimal("100").divide(factor)))
                )
            }
        }

    private fun held(): Positions =
        listOf("ONE", "TWO")
            .map { code ->
                val portfolio = Portfolio(id = code, code = code, currency = USD, base = USD, owner = owner)
                val position = Position(share, portfolio)
                position.quantityValues = QuantityValues(purchased = BigDecimal.TEN)
                position.applySplit(split.date, split.factor)
                portfolio to Positions(portfolio).also { it.add(position) }
            }.let { PortfolioConsolidation(mock()).consolidate(it.first().first, it) }

    @Test
    fun `should ask for prices per share of after a split, once for two portfolios`() {
        assertThat(PriceRequest.of(today.toString(), held()).splits).isEqualTo(mapOf(share.id to listOf(split)))
    }

    @Test
    fun `should measure the change of a week in the same shares before a split as after it`() {
        val positions = held()
        val holding = positions.positions.values.single()
        listOf(Position.In.TRADE, Position.In.PORTFOLIO).forEach {
            holding.getMoneyValues(it, USD).apply {
                marketValue = BigDecimal("2080")
                priceData = PriceData(close = BigDecimal("52"))
            }
        }
        val change =
            HoldingsChange(
                priceService,
                mock(),
                mock<TokenService> { on { bearerToken } doReturn "token" },
                DateUtils()
            ).of(positions, today.toString(), HoldingsChange.WEEK_DAYS)

        assertThat(change).isEqualByComparingTo("80")
        assertThat(asked.single().splits).containsOnlyKeys(share.id)
    }
}