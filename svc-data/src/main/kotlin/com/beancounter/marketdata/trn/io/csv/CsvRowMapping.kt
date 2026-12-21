package com.beancounter.marketdata.trn.io.csv

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.trn.io.TrnIoDefinition.Columns
import java.time.LocalDate

/**
 * One source row in Beancounter's column order.
 *
 * @property values one value per column of [CsvRowMapping.BC_COLUMNS], in its order
 * @property problems why the row cannot be recorded; empty when it can
 */
data class MappedRow(
    val values: List<String>,
    val problems: List<String>
)

/**
 * @property brokerId the brokerage account the rows belong to; "" for none
 * @property today the latest trade date a row may carry
 */
data class MappingContext(
    val brokerId: String,
    val today: LocalDate
)

/** What every date in a column says about its format. */
sealed interface DateEvidence {
    data class Proven(
        val format: CsvDateFormat,
        val evidence: String
    ) : DateEvidence

    data object Ambiguous : DateEvidence

    data class Conflict(
        val dayFirst: String,
        val monthFirst: String
    ) : DateEvidence

    data object None : DateEvidence
}

/**
 * Writes a user's CSV, in any layout, in Beancounter's column order, as bc-view's
 * `csvMapping.ts` and `useCsvSession.ts` do. The two must stay in step: a file recorded from
 * the web and again from the phone gets the same caller references, so the second recording
 * updates the transactions the first one wrote.
 */
internal object CsvRowMapping {
    /** The columns a mapped row carries: every import column except Tax, which no file maps. */
    val BC_COLUMNS: List<Columns> = Columns.entries.filter { it != Columns.Tax }

    /** The columns a user's own file can supply; the import fills in the rest. */
    val MAPPABLE_COLUMNS: List<Columns> =
        listOf(
            Columns.CallerId,
            Columns.Batch,
            Columns.Date,
            Columns.Type,
            Columns.Code,
            Columns.Market,
            Columns.Name,
            Columns.Quantity,
            Columns.Price,
            Columns.Fees,
            Columns.TradeAmount,
            Columns.CashAmount,
            Columns.TradeCurrency,
            Columns.CashCurrency,
            Columns.Comments
        )

    /** Beancounter's own format runs at least to Comments; the import reads every cell up to there. */
    private val BC_ROW_WIDTH = Columns.Comments.ordinal + 1

    private val REQUIRED = listOf(Columns.Date, Columns.Type, Columns.Code, Columns.Market, Columns.Quantity)

    /** The transaction types a source value can map to. */
    val TRN_TYPES: Set<TrnType> =
        setOf(
            TrnType.BUY,
            TrnType.SELL,
            TrnType.ADD,
            TrnType.REDUCE,
            TrnType.DIVI,
            TrnType.SPLIT,
            TrnType.DEPOSIT,
            TrnType.WITHDRAWAL,
            TrnType.INCOME,
            TrnType.EXPENSE,
            TrnType.DEDUCTION,
            TrnType.FX_BUY,
            TrnType.BALANCE,
            TrnType.COST_ADJUST
        )

    private val NUMERIC = setOf(Columns.Quantity, Columns.Price, Columns.Fees, Columns.TradeAmount, Columns.CashAmount)

    /** Digits with an optional sign, comma thousands groups and a point decimal. */
    private val NUMBER = Regex("""^-?(\d+|\d{1,3}(,\d{3})+)(\.\d+)?$""")
    private val NOT_NUMERIC = Regex("""[^0-9.,\-]""")

    private fun normalise(value: String): String = value.trim().lowercase()

    /**
     * True when the header row is Beancounter's own format, so nothing needs mapping: its
     * columns in order, at least up to Comments. svc-data's export, which ends with Tax, counts.
     */
    fun isBeancounterHeader(headers: List<String>): Boolean {
        if (headers.size < BC_ROW_WIDTH || headers.size > Columns.entries.size) return false
        return headers.withIndex().all { (index, header) ->
            normalise(header) == normalise(Columns.entries[index].name)
        }
    }

    /**
     * Refuses a mapping a client could not have built: a column list that does not match the
     * header count, a name that is not a mappable column, a column mapped twice, or a type value
     * mapped to a type no file can carry.
     */
    fun check(
        mapping: CsvMapping,
        headerCount: Int
    ) {
        val names = MAPPABLE_COLUMNS.map { it.name }.toSet()
        val mapped = mapping.columns.filterNotNull()
        val refusal =
            when {
                mapping.columns.size != headerCount -> {
                    "The mapping has ${mapping.columns.size} columns; the file has $headerCount"
                }
                mapped.any { it !in names } -> {
                    "${mapped.first { it !in names }} is not a column a file can map"
                }
                mapped.size != mapped.toSet().size -> {
                    "A column is mapped more than once"
                }
                mapping.typeValues.values.any { it !in TRN_TYPES } -> {
                    "${mapping.typeValues.values.first { it !in TRN_TYPES }} is not a type a file can record"
                }
                else -> {
                    null
                }
            }
        refusal?.let { throw BusinessException(it) }
    }

    /** The required columns a mapping does not yet supply. */
    fun missingRequired(mapping: CsvMapping): List<Columns> =
        REQUIRED.filter { column ->
            column.name !in mapping.columns && !(column == Columns.Market && mapping.market.isNotBlank())
        }

    /**
     * A number as svc-data parses it: no currency signs, spaces or thousands separators. Null
     * when what is left is not one number, such as a decimal comma ("1,23"), "1.234.56" or a
     * cell with no digits ("USD"), so the row is stopped rather than misread.
     */
    private fun cleanNumber(value: String): String? {
        if (value.isEmpty()) return ""
        val bare = value.replace(NOT_NUMERIC, "")
        return if (NUMBER.matches(bare)) bare.replace(",", "") else null
    }

    /** Writes each mapped cell through [set]; returns the cells that are not the number their column needs. */
    private fun writeCells(
        source: List<String>,
        mapping: CsvMapping,
        set: (Columns, String) -> Unit
    ): List<String> =
        mapping.columns.withIndex().mapNotNull { (at, name) ->
            val column = name?.let { Columns.valueOf(it) } ?: return@mapNotNull null
            val value = source.getOrElse(at) { "" }.trim()
            val written = if (column in NUMERIC) cleanNumber(value) else value
            if (written == null) "\"$value\" is not a number" else null.also { set(column, written) }
        }

    /** Each source row written in Beancounter's column order, with what stops it recording. */
    fun applyMapping(
        rows: List<List<String>>,
        mapping: CsvMapping,
        context: MappingContext
    ): List<MappedRow> = CallerRefs.withCallerRefs(rows.map { mapRow(it, mapping, context) })

    private fun mapRow(
        source: List<String>,
        mapping: CsvMapping,
        context: MappingContext
    ): MappedRow {
        val values = MutableList(BC_COLUMNS.size) { "" }

        fun set(
            column: Columns,
            value: String
        ) {
            values[BC_COLUMNS.indexOf(column)] = value
        }

        fun shown(column: Columns): String? {
            val at = mapping.columns.indexOf(column.name)
            return if (at < 0) null else source.getOrElse(at) { "" }.trim()
        }
        val problems = writeCells(source, mapping, ::set).toMutableList()
        set(Columns.Broker, context.brokerId)
        if (shown(Columns.Market).isNullOrEmpty()) set(Columns.Market, mapping.market.trim())

        shown(Columns.Type)?.let { typeShown ->
            val type = mapping.typeValues[typeShown]
            if (type != null) set(Columns.Type, type.name) else problems += "No type for \"$typeShown\""
        }
        shown(Columns.Date)?.let { dateShown ->
            val date = CsvDates.readDate(dateShown, mapping.dateFormat)
            when {
                date == null -> problems += "\"$dateShown\" is not a ${mapping.dateFormat.label} date"
                LocalDate.parse(date).isAfter(context.today) -> problems += "$date is after today"
                else -> set(Columns.Date, date)
            }
        }
        return MappedRow(values, problems)
    }

    /**
     * A Beancounter-format row as it is, with the brokerage account filled in, or a problem when
     * the row stops before Comments: the import reads every cell up to there.
     */
    fun beancounterRow(
        row: List<String>,
        brokerId: String
    ): MappedRow =
        if (row.size < BC_ROW_WIDTH) {
            MappedRow(row, listOf("The row has ${row.size} cells; Beancounter's format needs $BC_ROW_WIDTH"))
        } else {
            MappedRow(withBroker(row, brokerId), emptyList())
        }

    /** A Beancounter-format row as it is, with the brokerage account filled in where it names none. */
    fun withBroker(
        row: List<String>,
        brokerId: String
    ): List<String> {
        val at = Columns.Broker.ordinal
        if (row.getOrElse(at) { "" }.isNotBlank()) return row
        val filled = row.toMutableList()
        while (filled.size <= at) filled += ""
        filled[at] = brokerId
        return filled
    }
}