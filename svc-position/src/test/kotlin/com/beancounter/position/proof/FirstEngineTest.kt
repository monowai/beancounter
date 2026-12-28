package com.beancounter.position.proof

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.tuple
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * The adapter values a history on the dates production would, whatever dates it is asked for.
 */
class FirstEngineTest {
    @Test
    fun `should not take a deposit on a day nobody asked for as growth`() {
        val deposits =
            listOf("2026-03-02" to "1000", "2026-03-11" to "500").joinToString { (date, amount) ->
                """{"id":"d$date","type":"DEPOSIT","asset":"CASH:USD","date":"$date","tradeAmount":"$amount",""" +
                    """"tradeCurrency":"USD","cashCurrency":"USD","cashAmount":"$amount"}"""
            }
        val series =
            listOf("2026-03-02", "2026-03-20").joinToString {
                """{"date":"$it","prices":{},"ratesToPortfolio":{"USD":"1"}}"""
            }
        val history =
            """{"id":"h","asAt":"2026-03-20","portfolioCurrency":"USD","baseCurrency":"USD","assets":{},"prices":{},""" +
                """"rates":{"USD":{"portfolio":"1","base":"1"}},"trns":[$deposits],"series":[$series]}"""

        val growth = FirstEngine().value(JsonMapper.builder().build().readTree(history))["growth"] as List<*>

        assertThat(growth.map { it as Map<*, *> })
            .extracting({ it["date"] }, { it["marketValue"] }, { it["growthOf1000"] })
            .containsExactly(
                tuple("2026-03-02", "1000.00", "1000.00"),
                tuple("2026-03-20", "1500.00", "1000.00")
            )
    }
}
