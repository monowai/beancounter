package com.beancounter.marketdata.trn.io.csv

import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.trn.io.TrnIoDefinition.Columns
import com.beancounter.marketdata.trn.io.csv.CsvRowMapping.BC_COLUMNS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * A user's CSV written in Beancounter's column order. Ported from bc-view's
 * `csvMapping.test.ts`, so the web and the phone map a file the same way.
 */
class CsvRowMappingTest {
    private val headers = listOf("Trade Date", "Action", "Symbol", "Shares", "Price", "Commission", "Notes")

    private val mapping =
        CsvMapping(
            columns = listOf("Date", "Type", "Code", "Quantity", "Price", "Fees", null),
            typeValues = mapOf("Bought" to TrnType.BUY, "Sold" to TrnType.SELL, "Transfer in" to TrnType.ADD),
            dateFormat = CsvDateFormat.DAY_FIRST,
            market = "US"
        )

    private val context = MappingContext(brokerId = "b-ibkr", today = LocalDate.of(2026, 11, 19))

    private fun at(
        row: MappedRow,
        column: Columns
    ): String = row.values[BC_COLUMNS.indexOf(column)]

    @Test
    fun `should recognise a header row in Beancounter's own order, case and spacing aside`() {
        assertThat(CsvRowMapping.isBeancounterHeader(BC_COLUMNS.map { it.name })).isTrue()
        assertThat(CsvRowMapping.isBeancounterHeader(BC_COLUMNS.take(18).map { " ${it.name.lowercase()} " })).isTrue()
    }

    @Test
    fun `should recognise svc-data's own export, which ends with Tax`() {
        assertThat(CsvRowMapping.isBeancounterHeader(Columns.entries.map { it.name })).isTrue()
    }

    @Test
    fun `should not recognise another layout, or Beancounter's columns followed by more`() {
        assertThat(CsvRowMapping.isBeancounterHeader(headers)).isFalse()
        assertThat(CsvRowMapping.isBeancounterHeader(Columns.entries.map { it.name } + "Extra")).isFalse()
    }

    @Test
    fun `should write each row in Beancounter's column order`() {
        val row =
            CsvRowMapping
                .applyMapping(
                    listOf(listOf("03/02/2024", "Bought", "AAPL", "10", "150.25", "1.5", "first")),
                    mapping,
                    context
                ).single()

        assertThat(row.problems).isEmpty()
        assertThat(row.values).hasSize(22)
        // No Batch or ID column: the batch is the trade date, the id a stable key.
        assertThat(at(row, Columns.Batch)).isEqualTo("20240203")
        assertThat(at(row, Columns.CallerId)).matches("^AAPL-BUY-[0-9a-f]{8}$")
        assertThat(at(row, Columns.Type)).isEqualTo("BUY")
        assertThat(at(row, Columns.Market)).isEqualTo("US")
        assertThat(at(row, Columns.Code)).isEqualTo("AAPL")
        assertThat(at(row, Columns.Date)).isEqualTo("2024-02-03")
        assertThat(at(row, Columns.Quantity)).isEqualTo("10")
        assertThat(at(row, Columns.Price)).isEqualTo("150.25")
        assertThat(at(row, Columns.Fees)).isEqualTo("1.5")
        assertThat(at(row, Columns.Broker)).isEqualTo("b-ibkr")
    }

    @Test
    fun `should strip thousands separators and currency signs from numbers`() {
        val row =
            CsvRowMapping
                .applyMapping(
                    listOf(listOf("03/02/2024", "Sold", "MSFT", "1,200", "$1,050.10", "", "")),
                    mapping,
                    context
                ).single()

        assertThat(at(row, Columns.Quantity)).isEqualTo("1200")
        assertThat(at(row, Columns.Price)).isEqualTo("1050.10")
    }

    @Test
    fun `should stop a row whose number cannot be read rather than misread it`() {
        val rows =
            CsvRowMapping.applyMapping(
                listOf(
                    listOf("03/02/2024", "Bought", "SAP", "1,23", "1", "", ""),
                    listOf("03/02/2024", "Bought", "SAP", "1", "1.234.56", "", ""),
                    listOf("03/02/2024", "Bought", "SAP", "1", "1.234,56", "", ""),
                    listOf("03/02/2024", "Bought", "SAP", "1", "USD", "", "")
                ),
                mapping,
                context
            )

        assertThat(rows.map { it.problems }).containsExactly(
            listOf("\"1,23\" is not a number"),
            listOf("\"1.234.56\" is not a number"),
            listOf("\"1.234,56\" is not a number"),
            listOf("\"USD\" is not a number")
        )
    }

    @Test
    fun `should say what is wrong with a row it cannot record`() {
        val (unknownType, badDate, future) =
            CsvRowMapping.applyMapping(
                listOf(
                    listOf("03/02/2024", "Gifted", "AAPL", "1", "1", "", ""),
                    listOf("31/02/2024", "Bought", "AAPL", "1", "1", "", ""),
                    listOf("01/01/2027", "Bought", "AAPL", "1", "1", "", "")
                ),
                mapping,
                context
            )

        assertThat(unknownType.problems).containsExactly("No type for \"Gifted\"")
        assertThat(badDate.problems).containsExactly("\"31/02/2024\" is not a DD/MM/YYYY date")
        assertThat(future.problems).containsExactly("2027-01-01 is after today")
    }

    @Test
    fun `should take the market from a mapped column over the default, and the default for a blank cell`() {
        val withMarket = mapping.copy(columns = listOf("Date", "Type", "Code", "Quantity", "Price", "Fees", "Market"))

        val (shown, blank) =
            CsvRowMapping.applyMapping(
                listOf(
                    listOf("03/02/2024", "Bought", "BHP", "1", "1", "", "ASX"),
                    listOf("03/02/2024", "Bought", "AAPL", "1", "1", "", " ")
                ),
                withMarket,
                context
            )

        assertThat(at(shown, Columns.Market)).isEqualTo("ASX")
        assertThat(at(blank, Columns.Market)).isEqualTo("US")
    }

    @Test
    fun `should read ISO, US and day-first dates`() {
        fun read(
            format: CsvDateFormat,
            value: String
        ): String =
            at(
                CsvRowMapping
                    .applyMapping(
                        listOf(listOf(value, "Bought", "A", "1", "1", "", "")),
                        mapping.copy(dateFormat = format),
                        context
                    ).single(),
                Columns.Date
            )

        assertThat(read(CsvDateFormat.ISO, "2024-02-03")).isEqualTo("2024-02-03")
        assertThat(read(CsvDateFormat.MONTH_FIRST, "2/3/2024")).isEqualTo("2024-02-03")
        assertThat(read(CsvDateFormat.DAY_FIRST, "3/2/2024")).isEqualTo("2024-02-03")
    }

    @Test
    fun `should refuse a date before 1900 or that is not three whole numbers`() {
        assertThat(CsvDates.readDate("1899-12-31", CsvDateFormat.ISO)).isNull()
        assertThat(CsvDates.readDate("2024-02", CsvDateFormat.ISO)).isNull()
        assertThat(CsvDates.readDate("2024-0x-01", CsvDateFormat.ISO)).isNull()
        assertThat(CsvDates.readDate("2024.2.3", CsvDateFormat.ISO)).isEqualTo("2024-02-03")
    }

    @Test
    fun `should name the fields a mapping still needs, with a default market standing in for a column`() {
        assertThat(CsvRowMapping.missingRequired(mapping)).isEmpty()
        assertThat(
            CsvRowMapping.missingRequired(
                mapping.copy(columns = listOf("Date", null, "Code", null, null, null, null), market = "")
            )
        ).containsExactly(Columns.Type, Columns.Market, Columns.Quantity)
    }

    @Test
    fun `should prove day-first from any date whose first part is above 12`() {
        assertThat(CsvDates.inferDateFormat(listOf("03/02/2025", "20/02/2024")))
            .isEqualTo(DateEvidence.Proven(CsvDateFormat.DAY_FIRST, "20/02/2024"))
    }

    @Test
    fun `should prove month-first from any date whose second part is above 12`() {
        assertThat(CsvDates.inferDateFormat(listOf("03/02/2025", "2/20/2024")))
            .isEqualTo(DateEvidence.Proven(CsvDateFormat.MONTH_FIRST, "2/20/2024"))
    }

    @Test
    fun `should read a four-digit first part as ISO`() {
        assertThat(CsvDates.inferDateFormat(listOf("2024-02-03", "2025-11-01")))
            .isEqualTo(DateEvidence.Proven(CsvDateFormat.ISO, "2024-02-03"))
    }

    @Test
    fun `should say when every date fits both day-first and month-first`() {
        assertThat(CsvDates.inferDateFormat(listOf("03/02/2025", "01/04/2025", "")))
            .isEqualTo(DateEvidence.Ambiguous)
    }

    @Test
    fun `should say when the dates contradict each other`() {
        assertThat(CsvDates.inferDateFormat(listOf("20/02/2024", "2/20/2024")))
            .isEqualTo(DateEvidence.Conflict("20/02/2024", "2/20/2024"))
    }

    @Test
    fun `should have nothing to say about no dates`() {
        assertThat(CsvDates.inferDateFormat(listOf("", "  "))).isEqualTo(DateEvidence.None)
    }

    @Test
    fun `should take the ID and batch from mapped columns, so a re-import matches`() {
        val withIds = mapping.copy(columns = listOf("Date", "Type", "Code", "Quantity", "Price", "CallerId", "Batch"))

        val row =
            CsvRowMapping
                .applyMapping(
                    listOf(listOf("03/02/2024", "Bought", "AAPL", "10", "150", "T-77", "BATCH-9")),
                    withIds,
                    context
                ).single()

        assertThat(at(row, Columns.CallerId)).isEqualTo("T-77")
        assertThat(at(row, Columns.Batch)).isEqualTo("BATCH-9")
    }

    @Test
    fun `should give the same row the same generated ID every time, and identical rows distinct ones`() {
        val rows =
            listOf(
                listOf("03/02/2024", "Bought", "AAPL", "10", "150", "", ""),
                listOf("03/02/2024", "Bought", "AAPL", "10", "150", "", "")
            )

        val first = CsvRowMapping.applyMapping(rows, mapping, context)
        val again = CsvRowMapping.applyMapping(rows, mapping, context)

        assertThat(first.map { at(it, Columns.CallerId) }).isEqualTo(again.map { at(it, Columns.CallerId) })
        assertThat(at(first[1], Columns.CallerId)).isEqualTo("${at(first[0], Columns.CallerId)}-2")
    }

    @Test
    fun `should stop a row whose ID repeats one already in the same batch`() {
        val withIds = mapping.copy(columns = listOf("Date", "Type", "Code", "Quantity", "Price", "CallerId", "Batch"))

        val (_, repeat) =
            CsvRowMapping.applyMapping(
                listOf(
                    listOf("03/02/2024", "Bought", "AAPL", "10", "150", "T-1", "B"),
                    listOf("04/02/2024", "Sold", "MSFT", "1", "400", "T-1", "B")
                ),
                withIds,
                context
            )

        assertThat(repeat.problems).containsExactly("ID \"T-1\" is already used in batch B")
    }

    /**
     * Literal caller ids computed by bc-view's `applyMapping` for the same rows, so a file
     * recorded from the web and again from the phone updates the same transactions.
     */
    @Test
    fun `should generate the caller ids bc-view generates for the same rows`() {
        val rows =
            CsvRowMapping.applyMapping(
                listOf(
                    listOf("03/02/2024", "Bought", "AAPL", "10", "150.25", "1.5", "first"),
                    listOf("03/02/2024", "Bought", "AAPL", "10", "150.25", "1.5", "again"),
                    listOf("04/02/2024", "Sold", "MSFT", "1,200", "$1,050.10", "", ""),
                    listOf("31/02/2024", "Bought", "AAPL", "10", "150.25", "", ""),
                    listOf("05/02/2024", "Bought", "Café", "0.5", "1", "", "")
                ),
                mapping,
                context
            )

        assertThat(rows.map { at(it, Columns.Batch) to at(it, Columns.CallerId) }).containsExactly(
            "20240203" to "AAPL-BUY-8fef9b5c",
            "20240203" to "AAPL-BUY-8fef9b5c-2",
            "20240204" to "MSFT-SELL-bbfd8419",
            "31/02/2024" to "AAPL-BUY-39c8d453",
            "20240205" to "Café-BUY-eb54819d"
        )
    }

    @Test
    fun `should fill the broker into a Beancounter-format row that names none and keep one it names`() {
        val blank = listOf("B", "C", "BUY", "US", "AAPL")
        val named = List(20) { if (it == Columns.Broker.ordinal) "b-own" else "" }

        assertThat(CsvRowMapping.withBroker(blank, "b-1")).hasSize(20).endsWith("b-1")
        assertThat(CsvRowMapping.withBroker(named, "b-1")[Columns.Broker.ordinal]).isEqualTo("b-own")
    }
}