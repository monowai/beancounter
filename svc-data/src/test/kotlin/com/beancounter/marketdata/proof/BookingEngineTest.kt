package com.beancounter.marketdata.proof

import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.tuple
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate

/** The adapter books a made-up history through bc-data's own code and serves what bc-data would. */
class BookingEngineTest {
    @Test
    fun `should move a trade's cash from the portfolio that pays for it on the trade date`() {
        val booked = book(trns = listOf(buy("t1", "2020-03-02", settles = "2020-03-05")))

        assertThat(booked.trns("P1"))
            .extracting({ it.trnType }, { it.tradeDate }, { it.cashAmount.toInt() })
            .containsExactlyInAnyOrder(
                tuple(TrnType.BUY, LocalDate.parse("2020-03-02"), -1000),
                tuple(TrnType.DEPOSIT, LocalDate.parse("2020-03-02"), 1000)
            )
        assertThat(booked.trns("P2"))
            .extracting({ it.trnType }, { it.tradeDate }, { it.cashAmount.toInt() })
            .containsExactly(tuple(TrnType.WITHDRAWAL, LocalDate.parse("2020-03-02"), -1000))
    }

    @Test
    fun `should serve each trade its category, currency and stated contribution`() {
        val booked =
            book(
                trns =
                    listOf(
                        """{"id":"t1","portfolio":"P1","type":"BALANCE","asset":"PEN","date":"2020-03-02","tradeAmount":"500",
                            "tradeCurrency":"SGD","rateToPortfolio":"0.7","rateToBase":"1","contribution":"20"}"""
                    )
            )

        val balance = booked.trns("P1").single()
        assertThat(balance.contribution).isEqualByComparingTo("20")
        assertThat(balance.asset.effectiveReportCategory).isEqualTo("Retirement Fund")
        assertThat(balance.asset.market.code).isEqualTo("PRIVATE")
        assertThat(balance.tradePortfolioRate).isEqualByComparingTo("0.7")
    }

    @Test
    fun `should look up a rate the trade does not carry, and refuse the trade when there is none`() {
        val foreign = buy("t1", "2020-03-02").replace(""""rateToBase":"1.4"""", """"rateToBase":null""")

        assertThat(book(trns = listOf(foreign), rate = "1.35").trns("P1").first().tradeBaseRate)
            .isEqualByComparingTo("1.35")
        assertThatThrownBy { book(trns = listOf(foreign), rate = null) }.hasMessageContaining("Missing FX rate")
    }

    @Test
    fun `should serve neither a proposed trade nor one still to come`() {
        val proposed = buy("t2", "2020-03-02").replace(""""type"""", """"status":"PROPOSED","type"""")

        val booked = book(trns = listOf(buy("t1", "2020-03-02"), proposed, buy("t3", "2020-05-01")))

        assertThat(
            booked.trns("P1").filter { it.trnType == TrnType.BUY }.map { it.callerRef?.callerId }
        ).containsExactly("t1")
    }

    @Test
    fun `should net a broker's units over the split, and forget the history before`() {
        val split =
            """{"id":"t2","portfolio":"P1","type":"SPLIT","asset":"AAA","date":"2020-03-03","quantity":"2","tradeAmount":"0",
                "tradeCurrency":"USD","rateToPortfolio":"1","rateToBase":"1.4"}"""

        repeat(2) {
            val booked = book(trns = listOf(buy("t1", "2020-03-02"), split))
            assertThat(BigDecimal(booked["brokerHoldings"]["B1"]["AAA"].asString())).isEqualByComparingTo("20")
        }
    }

    private fun JsonNode.trns(portfolio: String) =
        BcJson.objectMapper
            .treeToValue(this["trns"][portfolio], TrnResponse::class.java)
            .data
            .toTrns()

    private fun buy(
        id: String,
        date: String,
        settles: String = date
    ) = """{"id":"$id","portfolio":"P1","type":"BUY","asset":"AAA","date":"$date","settleDate":"$settles","broker":"B1",
        "quantity":"10","tradeAmount":"1000","tradeCurrency":"USD","cashCurrency":"USD","cashAmount":"-1000",
        "rateToPortfolio":"1","rateToBase":"1.4"}"""

    private fun book(
        trns: List<String>,
        rate: String? = "1.4"
    ): JsonNode {
        val history =
            """{"id":"w1","asAt":"2020-04-01","ownerCashPortfolio":null,
              "portfolios":[{"id":"P1","currency":"USD","base":"SGD","cashPortfolio":"P2"},
                            {"id":"P2","currency":"SGD","base":"SGD","cashPortfolio":null}],
              "assets":{"AAA":{"currency":"USD","class":"Equity","sector":"Energy","market":"NYSE"},
                        "PEN":{"currency":"SGD","class":"Retirement Fund","market":"PRIVATE"}},
              "series":[{"date":"2020-03-02","prices":{},"rates":{"USD":{"SGD":${rate?.let {
                "\"$it\""
            }}},"SGD":{"USD":"0.7"}}}],
              "trns":[${trns.joinToString()}]}"""
        val mapper = BcJson.objectMapper
        return mapper.valueToTree(engine.book(mapper.readTree(history)))
    }

    companion object {
        private val engine = BookingEngine()
    }
}