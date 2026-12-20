package com.beancounter.marketdata.trn.io.csv

import com.beancounter.common.contracts.Payload
import com.beancounter.common.model.TrnType
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * A user's transaction CSV, already split into cells, to preview or record into [portfolioId].
 *
 * @property brokerId the brokerage account the rows belong to; written into each row's Broker
 * column, and into a Beancounter-format row that names none
 * @property headers the file's header row
 * @property rows the data rows; blank rows and rows whose first cell starts with `#` are skipped
 * @property mapping how the columns map; null only when [headers] are Beancounter's own
 * @property dateFormatConfirmed the user chose the date format, for dates that fit more than one
 * @property record false previews the rows and writes nothing; true records every row without
 * a problem
 */
data class CsvImportRequest(
    val portfolioId: String,
    val brokerId: String? = null,
    val headers: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val mapping: CsvMapping? = null,
    val dateFormatConfirmed: Boolean = false,
    val record: Boolean = false
)

/**
 * How a user's file maps onto Beancounter's columns.
 *
 * @property columns the Beancounter column each source column feeds, by position; null to ignore it
 * @property typeValues each value in the source type column, mapped to a transaction type
 * @property market the market for every row whose Market cell is blank or unmapped; "" for none
 */
data class CsvMapping(
    val columns: List<String?> = emptyList(),
    val typeValues: Map<String, TrnType> = emptyMap(),
    val dateFormat: CsvDateFormat = CsvDateFormat.ISO,
    val market: String = ""
)

/** The date layouts a mapped file can use; [label] is how a client names it. */
enum class CsvDateFormat(
    val label: String
) {
    @JsonProperty("YYYY-MM-DD")
    ISO("YYYY-MM-DD"),

    @JsonProperty("DD/MM/YYYY")
    DAY_FIRST("DD/MM/YYYY"),

    @JsonProperty("MM/DD/YYYY")
    MONTH_FIRST("MM/DD/YYYY")
}

/** What the file's dates say about their format, read from every value. */
enum class DateStatus {
    /** The dates fit one format only. */
    PROVEN,

    /** Every date fits both day-first and month-first: recording waits for the user to confirm. */
    AMBIGUOUS,

    /** Some dates are day-first and others month-first: nothing can be recorded. */
    CONFLICT,

    /** There are no dates to read, or the file is in Beancounter's own format. */
    NONE
}

/** @property format the format the dates prove; null unless [status] is [DateStatus.PROVEN] */
data class DateCheck(
    val format: CsvDateFormat?,
    val status: DateStatus
)

/**
 * One source row.
 *
 * @property index the row's position in the request's rows
 * @property row the row in Beancounter's column order; null when it has problems
 * @property problems why the row cannot be recorded; empty when it can
 */
data class CsvImportRow(
    val index: Int,
    val row: List<String>?,
    val problems: List<String>
)

/**
 * @property missing the required Beancounter columns the mapping does not supply
 * @property recorded how many rows were recorded; 0 for a preview
 */
data class CsvImportResult(
    val rows: List<CsvImportRow>,
    val dateFormat: DateCheck,
    val missing: List<String>,
    val recorded: Int = 0
)

data class CsvImportResponse(
    override val data: CsvImportResult
) : Payload<CsvImportResult>