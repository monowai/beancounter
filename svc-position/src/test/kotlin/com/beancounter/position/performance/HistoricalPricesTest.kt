package com.beancounter.position.performance

import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.QuantityValues
import com.beancounter.position.Constants.Companion.SGD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.Constants.Companion.owner
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * How one performance pass prices a position on a valuation date: the close on the
 * date, else a PRIVATE asset's latest price.
 */
class HistoricalPricesTest {
    private val valuationDate = LocalDate.of(2024, 6, 3)
    private val portfolio =
        Portfolio(id = "hp-pf", code = "HP", name = "Historical prices", currency = USD, base = USD, owner = owner)
    private val listed = Asset(code = "LISTED", id = "LISTED-id", name = "Listed", market = Market("US", USD.code))

    @Test
    fun `should be worth nothing when the close on the date is zero`() {
        val prices =
            HistoricalPrices(
                pricesOf(MarketData(listed, valuationDate, close = BigDecimal.ZERO)),
                emptyMap(),
                TwrBoundary()
            )

        val held = position(listed, averageCost = "20")

        assertThat(prices.on(valuationDate).unitValue(held, USD)).isEqualByComparingTo("0")
    }

    @Test
    fun `should keep a PRIVATE asset's last positive price when a later row closes at zero`() {
        val property = Asset(code = "HOUSE", id = "HOUSE-id", name = "House", market = Market("PRIVATE", USD.code))
        val priced = valuationDate.minusMonths(2)
        val zeroed = valuationDate.minusMonths(1)
        val prices =
            HistoricalPrices(
                pricesOf(
                    MarketData(property, priced, close = BigDecimal("500")),
                    MarketData(property, zeroed, close = BigDecimal.ZERO)
                ),
                emptyMap(),
                TwrBoundary()
            )

        val unitValue = prices.on(valuationDate).unitValue(position(property, averageCost = "20"), USD)

        assertThat(unitValue).isEqualByComparingTo("500")
    }

    @Test
    fun `should not know what growth measures when a PRIVATE asset only ever closed at zero`() {
        val property = Asset(code = "HOUSE", id = "HOUSE-id", name = "House", market = Market("PRIVATE", USD.code))
        val prices =
            HistoricalPrices(
                pricesOf(MarketData(property, valuationDate.minusMonths(1), close = BigDecimal.ZERO)),
                emptyMap(),
                TwrBoundary.EVERYTHING
            )
        val held = Positions(portfolio).apply { add(position(property, averageCost = "20")) }

        assertThat(prices.on(valuationDate).marketValue(held, USD)).isNull()
        assertThat(prices.on(valuationDate).growthValue(held, USD)).isNull()
    }

    @Test
    fun `should put a PRIVATE asset's latest price on the share basis of a date before its split`() {
        val fund = Asset(code = "FUND", id = "FUND-id", name = "Fund", market = Market("PRIVATE", USD.code))
        val priced = valuationDate.plusMonths(2)
        val prices =
            HistoricalPrices(
                pricesOf(MarketData(fund, priced, close = BigDecimal("50")))
                    .copy(splitFactors = mapOf(valuationDate.toString() to mapOf(fund.id to BigDecimal.TEN))),
                emptyMap(),
                TwrBoundary()
            )
        val holding = position(fund, averageCost = "20")

        assertThat(prices.on(valuationDate).unitValue(holding, USD)).isEqualByComparingTo("500")
        assertThat(prices.on(priced).unitValue(holding, USD)).isEqualByComparingTo("50")
    }

    @Test
    fun `should not know the value without a rate on the date, whatever another day's was`() {
        val prices = sgdPrices(valuationDate.minusDays(1) to "0.70", valuationDate.plusDays(1) to "0.80")

        assertThat(prices.on(valuationDate).unitValue(position(sgdListed, averageCost = "20"), USD)).isNull()
    }

    @Test
    fun `should take growth over a day without a rate at the last known one, and never a later one`() {
        val held = Positions(portfolio).apply { add(position(sgdListed, averageCost = "20")) }
        val before = sgdPrices(valuationDate.minusDays(1) to "0.70", valuationDate.plusDays(1) to "0.80")
        val onlyAfter = sgdPrices(valuationDate.plusDays(1) to "0.80")

        assertThat(before.on(valuationDate).marketValue(held, USD)).isNull()
        assertThat(before.on(valuationDate).growthValue(held, USD))
            .isEqualByComparingTo(
                BigDecimal("14").multiply(
                    held.positions.values
                        .single()
                        .quantityValues
                        .getTotal()
                )
            )
        assertThat(onlyAfter.on(valuationDate).growthValue(held, USD)).isNull()
    }

    @Test
    fun `should value from closes sent without their rows, each as traded on its date`() {
        val day = valuationDate.toString()
        val prices =
            HistoricalPrices(
                BulkPriceResponse(
                    closes = mapOf(day to mapOf(listed.id to BigDecimal("30"))),
                    splitFactors = mapOf(day to mapOf(listed.id to BigDecimal("4")))
                ),
                emptyMap(),
                TwrBoundary()
            )

        assertThat(prices.on(valuationDate).unitValue(position(listed, averageCost = "20"), USD))
            .isEqualByComparingTo("120")
    }

    @Test
    fun `should convert at the rate of the date`() {
        val prices = sgdPrices(valuationDate.minusDays(1) to "0.70", valuationDate to "0.75")

        assertThat(prices.on(valuationDate).unitValue(position(sgdListed, averageCost = "20"), USD))
            .isEqualByComparingTo("15")
    }

    @Test
    fun `should value many units of a low price in another currency to the cent`() {
        // SGD 0.034 is USD 0.0255 a unit, so 10,000 of them are USD 255.
        val prices =
            HistoricalPrices(
                pricesOf(MarketData(sgdListed, valuationDate, close = BigDecimal("0.034"))),
                mapOf(valuationDate.toString() to sgdToUsd("0.75")),
                TwrBoundary()
            ).on(valuationDate)
        val many =
            position(sgdListed, averageCost = "0.03").apply {
                quantityValues = QuantityValues(purchased = BigDecimal("10000"))
            }
        val held = Positions(portfolio).apply { add(many) }

        assertThat(prices.marketValue(held, USD)).isEqualByComparingTo("255")
        assertThat(prices.growthValue(held, USD)).isEqualByComparingTo("255")
    }

    private val sgdListed =
        Asset(code = "SGLISTED", id = "SGLISTED-id", name = "SG listed", market = Market("SGX", currencyId = SGD.code))

    private fun sgdToUsd(rate: String) =
        FxPairResults(
            mapOf(IsoCurrencyPair(SGD.code, USD.code) to FxRate(from = SGD, to = USD, rate = BigDecimal(rate)))
        )

    private fun sgdPrices(vararg rates: Pair<LocalDate, String>) =
        HistoricalPrices(
            pricesOf(MarketData(sgdListed, valuationDate, close = BigDecimal("20"))),
            rates.associate { (date, rate) -> date.toString() to sgdToUsd(rate) },
            TwrBoundary()
        )

    private fun position(
        asset: Asset,
        averageCost: String
    ): Position =
        Position(asset, portfolio).apply {
            quantityValues = QuantityValues(purchased = BigDecimal.TEN)
            moneyValues.getValue(Position.In.TRADE).averageCost = BigDecimal(averageCost)
        }

    private fun pricesOf(vararg closes: MarketData) =
        BulkPriceResponse(closes.associate { it.priceDate.toString() to listOf(it) })

    @Test
    fun `should not know what the holdings are worth when one of them has no price`() {
        val prices =
            HistoricalPrices(
                pricesOf(MarketData(listed, valuationDate, close = BigDecimal("30"))),
                emptyMap(),
                TwrBoundary()
            )
        val unpriced = Asset(code = "OTHER", id = "OTHER-id", name = "Other", market = Market("US", USD.code))
        val positions = Positions(portfolio).apply { add(position(listed, averageCost = "20")) }

        assertThat(prices.on(valuationDate).marketValue(positions, USD)).isEqualByComparingTo("300")
        positions.add(position(unpriced, averageCost = "20"))
        assertThat(prices.on(valuationDate).marketValue(positions, USD)).isNull()
    }
}