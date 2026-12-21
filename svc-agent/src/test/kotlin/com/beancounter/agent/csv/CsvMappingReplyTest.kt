package com.beancounter.agent.csv

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** A model's mapping reply, checked as bc-view's parseMappingReply checks it. */
class CsvMappingReplyTest {
    @Test
    fun `should accept a well-formed reply and drop unknown columns and types`() {
        val parsed =
            CsvMappingReply.parse(
                """{"columns":["Date","Type","Bogus","Quantity"],
                   "typeValues":{"Bought":"BUY","Odd":"NOPE"},
                   "dateFormat":"DD/MM/YYYY","market":"US"}""",
                4
            )

        assertThat(parsed)
            .isEqualTo(
                CsvMapping(
                    columns = listOf("Date", "Type", null, "Quantity"),
                    typeValues = mapOf("Bought" to "BUY"),
                    dateFormat = "DD/MM/YYYY",
                    market = "US"
                )
            )
    }

    @Test
    fun `should pad or trim the columns to the header count and map a column once`() {
        assertThat(
            CsvMappingReply
                .parse("""{"columns":["Code","Code"],"typeValues":{},"dateFormat":"YYYY-MM-DD"}""", 3)
                .columns
        ).containsExactly("Code", null, null)
        assertThat(
            CsvMappingReply
                .parse("""{"columns":["Code","Price","Fees"],"dateFormat":"YYYY-MM-DD"}""", 2)
                .columns
        ).containsExactly("Code", "Price")
    }

    @Test
    fun `should refuse a column Beancounter fills in itself`() {
        assertThat(
            CsvMappingReply.parse("""{"columns":["Status","Broker"],"dateFormat":"MM/DD/YYYY"}""", 2).columns
        ).containsExactly(null, null)
    }

    @Test
    fun `should default a missing or non-text market to empty and missing types to none`() {
        val parsed = CsvMappingReply.parse("""{"columns":[],"dateFormat":"YYYY-MM-DD","market":7}""", 1)

        assertThat(parsed.market).isEmpty()
        assertThat(parsed.typeValues).isEmpty()
        assertThat(parsed.columns).containsExactly(null)
    }

    @Test
    fun `should read a reply wrapped in a code fence`() {
        assertThat(
            CsvMappingReply.parse("```json\n{\"columns\":[\"Date\"],\"dateFormat\":\"YYYY-MM-DD\"}\n```", 1).columns
        ).containsExactly("Date")
    }

    @Test
    fun `should reject a date format it does not know`() {
        assertThatThrownBy {
            CsvMappingReply.parse("""{"columns":[],"typeValues":{},"dateFormat":"whenever"}""", 2)
        }.isInstanceOf(UnsuggestedMapping::class.java)
        assertThatThrownBy { CsvMappingReply.parse("""{"columns":[]}""", 2) }
            .isInstanceOf(UnsuggestedMapping::class.java)
    }

    @Test
    fun `should reject a reply whose columns are not a list`() {
        assertThatThrownBy { CsvMappingReply.parse("""{"columns":"nope","dateFormat":"YYYY-MM-DD"}""", 2) }
            .isInstanceOf(UnsuggestedMapping::class.java)
        assertThatThrownBy { CsvMappingReply.parse("""{"dateFormat":"YYYY-MM-DD"}""", 2) }
            .isInstanceOf(UnsuggestedMapping::class.java)
    }

    @Test
    fun `should reject a reply that is not a JSON object`() {
        listOf("not json", "", "null", "[1,2]", "\"text\"", """{"columns":[""").forEach { reply ->
            assertThatThrownBy { CsvMappingReply.parse(reply, 2) }
                .`as`(reply)
                .isInstanceOf(UnsuggestedMapping::class.java)
        }
    }
}