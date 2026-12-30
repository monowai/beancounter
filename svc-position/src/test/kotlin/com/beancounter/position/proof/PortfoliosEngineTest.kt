package com.beancounter.position.proof

import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.AccountingType
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson
import com.beancounter.common.utils.DateUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate

/** The adapter answers with svc-position's own responses for what bc-data served. */
class PortfoliosEngineTest {
    private val usd = Currency("USD")
    private val sgd = Currency("SGD")
    private val first = Portfolio("P1", currency = usd, base = sgd)
    private val second = Portfolio("P2", currency = sgd, base = sgd)
    private val share =
        Asset("AAA", market = Market("NYSE"), accountingType = AccountingType("a", "EQUITY", usd))
    private val fund =
        Asset("FND", market = Market("NYSE"), category = "ETF", accountingType = AccountingType("e", "ETF", usd))

    @Test
    fun `should value each portfolio, and all of them in the display currency`() {
        val answer = answer()

        assertThat(answer["portfolios"]["P1"].marketValue("AAA", "PORTFOLIO")).isEqualByComparingTo("1100")
        assertThat(answer["portfolios"]["P2"].marketValue("AAA", "PORTFOLIO")).isEqualByComparingTo("1540")
        assertThat(answer["combined"].marketValue("AAA", "PORTFOLIO")).isEqualByComparingTo("3080")
    }

    @Test
    fun `should serve the day's change with the price, as bc-data does`() {
        val price =
            answer()["combined"]["positions"]["positions"]
                .values()
                .single { it["asset"]["code"].asString() == "AAA" }["moneyValues"]["TRADE"]["priceData"]

        assertThat(price["change"].decimalValue()).isEqualByComparingTo("10")
        assertThat(price["changePercent"].decimalValue()).isEqualByComparingTo("0.1")
    }

    @Test
    fun `should put each class and sector of a holding in the allocation`() {
        val combined = answer()["combined"]

        assertThat(
            combined["allocation"]["categoryBreakdown"]["Equity"]["percentage"].decimalValue()
        ).isEqualByComparingTo("73.33")
        assertThat(combined["sectors"]["exposures"].values().map { it["sector"].asString() })
            .containsExactlyInAnyOrder("Energy", "Financials")
    }

    @Test
    fun `should count an account outside the portfolios in the net worth, and value each portfolio there`() {
        val netWorth = answer()["netWorth"]

        assertThat(netWorth["totalValue"].decimalValue()).isEqualByComparingTo("5200")
        assertThat(netWorth["healthcareReserve"].decimalValue()).isEqualByComparingTo("500")
        assertThat(
            netWorth["portfolios"].values().map { it["value"].decimalValue().toInt() }
        ).containsExactly(2660, 1540)
    }

    @Test
    fun `should chart growth up to the closing date and no further`() {
        val series = answer()["portfolios"]["P1"]["performance"]["series"].values()

        assertThat(series.last()["date"].asString()).isEqualTo("2020-04-01")
        assertThat(series.map { it["date"].asString() }).contains("2020-03-02")
    }

    @Test
    fun `should serve the rate of the day asked for`() {
        val served = ServedHistory()
        served.history =
            BcJson.objectMapper.readTree(
                """{"asAt":"2020-04-01","rates":{"USD":{"SGD":"1.4"}},
                  "series":[{"date":"2020-03-02","rates":{"USD":{"SGD":"1.3"}}}]}"""
            )

        assertThat(served.usdToSgd("2020-03-05")).isEqualByComparingTo("1.3")
        assertThat(served.usdToSgd("2020-04-01")).isEqualByComparingTo("1.4")
        assertThat(served.usdToSgd(DateUtils.TODAY)).isEqualByComparingTo("1.4")
    }

    @Test
    fun `should serve closes on today's share basis, with what a share has since become`() {
        val served = ServedHistory()
        served.history =
            BcJson.objectMapper.readTree(
                """{"asAt":"2020-04-01","portfolios":[{"id":"P1"}],
                  "series":[{"date":"2020-03-02","prices":{"AAA":"50"}},{"date":"2020-03-20","prices":{"AAA":"6"}}],
                  "served":{"trns":{"P1":${BcJson.objectMapper.writeValueAsString(
                    TrnResponse(listOf(buy(first, share)))
                )}}}}"""
            )

        val prices =
            served.prices.getBulkPrices(
                BulkPriceRequest(
                    dates = listOf("2020-03-02", "2020-03-20"),
                    assets = listOf(PriceAsset(share)),
                    splits = mapOf(share.id to listOf(SplitEvent(LocalDate.parse("2020-03-20"), BigDecimal.TEN)))
                ),
                "token"
            )

        val closes =
            prices.data.mapValues {
                it.value
                    .single()
                    .close
                    .toInt()
            }
        assertThat(closes).isEqualTo(mapOf("2020-03-02" to 5, "2020-03-20" to 6))
        assertThat(prices.splitFactors.getValue("2020-03-02").getValue(share.id)).isEqualByComparingTo("10")
    }

    private fun ServedHistory.usdToSgd(date: String): BigDecimal =
        fx
            .getRates(FxRequest(date, mutableSetOf(IsoCurrencyPair("USD", "SGD"))))
            .data.rates.values
            .single()
            .rate

    @Test
    fun `should say which view failed and still answer the others`() {
        val answer = answer(firstTrns = listOf(buy(first, share).copy(trnType = TrnType.SELL, broker = null)))

        assertThat(answer["portfolios"]["P1"]["error"].asString()).isNotBlank()
        assertThat(answer["portfolios"]["P2"].marketValue("AAA", "PORTFOLIO")).isEqualByComparingTo("1540")
        assertThat(answer["brokerView"]["B1"]["AAA"].asString()).isEqualTo("20")
    }

    private fun JsonNode.marketValue(
        code: String,
        view: String
    ): BigDecimal =
        this["positions"]["positions"]
            .values()
            .single { it["asset"]["code"].asString() == code }["moneyValues"][view]["marketValue"]
            .decimalValue()

    private fun buy(
        portfolio: Portfolio,
        asset: Asset
    ) = Trn(
        id = "${portfolio.id}-${asset.id}",
        trnType = TrnType.BUY,
        tradeDate = LocalDate.parse("2020-03-02"),
        asset = asset,
        quantity = BigDecimal.TEN,
        tradeAmount = BigDecimal("1000"),
        tradeCurrency = usd,
        tradeBaseRate = BigDecimal("1.3"),
        tradePortfolioRate = if (portfolio.currency == usd) BigDecimal.ONE else BigDecimal("1.3"),
        portfolio = portfolio
    )

    private fun answer(firstTrns: List<Trn> = listOf(buy(first, share), buy(first, fund))): JsonNode {
        val served =
            mapOf(
                "trns" to
                    mapOf(
                        "P1" to TrnResponse(firstTrns),
                        "P2" to TrnResponse(listOf(buy(second, share)))
                    ),
                "proposedCash" to mapOf("P1" to TrnResponse(emptyList()), "P2" to TrnResponse(emptyList())),
                "brokerHoldings" to mapOf("B1" to mapOf("AAA" to "20"))
            )
        val rates = """{"USD":{"SGD":"1.4"},"SGD":{"USD":"0.7"}}"""
        val history =
            """{"id":"w1","asAt":"2020-04-01","displayCurrency":"SGD",
              "portfolios":[{"id":"P1","currency":"USD","base":"SGD"},{"id":"P2","currency":"SGD","base":"SGD"}],
              "assets":{"AAA":{"class":"Equity","sector":"Energy","market":"NYSE"},
                        "FND":{"class":"ETF","sector":null,"market":"NYSE","sectorWeights":{"Energy":"40","Financials":"60"}}},
              "prices":{"AAA":"110","FND":"80"},"previousPrices":{"AAA":"100","FND":"80"},"rates":$rates,
              "standaloneAccounts":[{"id":"CPF","currency":"SGD","balances":{"OA":"1000","MA":"500"}}],
              "series":[{"date":"2020-03-02","prices":{"AAA":"100","FND":"100"},"rates":$rates},
                        {"date":"2020-04-01","prices":{"AAA":"110","FND":"80"},"rates":$rates}],
              "served":${BcJson.objectMapper.writeValueAsString(served)}}"""
        val mapper = BcJson.objectMapper
        return mapper.valueToTree(PortfoliosEngine().value(mapper.readTree(history)))
    }
}