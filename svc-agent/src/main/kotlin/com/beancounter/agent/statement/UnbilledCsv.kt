package com.beancounter.agent.statement

import com.opencsv.CSVReaderBuilder
import com.opencsv.RFC4180ParserBuilder
import com.opencsv.exceptions.CsvException
import java.io.IOException
import java.io.StringReader
import java.time.LocalDate

/**
 * A CSV of a card's transactions, as a bank lets its holder download before the statement is made:
 * perhaps some lines about the card, perhaps the columns' names, then a row per transaction. Banks
 * name and order the columns their own way, so [UnbilledCsvReader] finds out which is which.
 *
 * @property heading the cells above the columns' names, which can say the card, date and currency
 * @property columns each column's name; blank when the file does not name them
 * @property rows the cells of each row under the names, as many as there are [columns]
 */
class UnbilledCsv private constructor(
    val heading: List<String>,
    val columns: List<String>,
    val rows: List<List<String>>
) {
    companion object {
        /** A transaction prints at least a date, what it was and an amount. */
        private const val MIN_CELLS = 3

        /** More than a card's transactions need. A few wide rows among many would else fill the memory. */
        private const val MAX_COLUMNS = 50
        private const val MAX_ROWS = 5_000
        private const val MAX_CELL = 500
        private const val MIN_NAMES = 2
        private val COLUMN_NAME =
            Regex(
                """\b(?:date|description|details|narrative|particulars|merchant|payee|memo|reference|""" +
                    """amount|debit|credit|balance|currency|type|status|category)\b""",
                RegexOption.IGNORE_CASE
            )
        private val HUMP = Regex("""(?<=[a-z])(?=[A-Z])""")
        private val JOINT = Regex("""[_\-.]+""")
        private const val BYTE_ORDER_MARK = "\uFEFF"

        /**
         * [bytes] as such a file; null when no row of it prints both a date and an amount.
         *
         * @throws UnreadableStatementException when it has more rows or columns, or a longer cell, than a
         * card's transactions need
         */
        fun of(bytes: ByteArray): UnbilledCsv? {
            val cells =
                cells(bytes.toString(Charsets.UTF_8).removePrefix(BYTE_ORDER_MARK))
                    .filter { row -> row.any(String::isNotEmpty) }
            val first = cells.indexOfFirst(::isTransaction)
            if (first < 0) return null
            val above = cells.take(first)
            val names = above.lastOrNull()?.takeIf(::isNames)
            val rows = cells.drop(first)
            val width = maxOf(names.orEmpty().size, rows.maxOf { it.size })
            return UnbilledCsv(
                heading = (if (names == null) above else above.dropLast(1)).flatten().filter(String::isNotEmpty),
                columns = names.orEmpty().padded(width),
                rows = rows.map { it.padded(width) }
            )
        }

        /** The one [text] prints as a whole date, or null. */
        fun date(text: String): LocalDate? =
            text.takeIf { it.any(Char::isDigit) }?.let { StatementDates.all(listOf(it), null).single() }

        /** Whether [text] is a date or an amount. */
        fun isFigure(text: String): Boolean = CsvAmount.parse(text) != null || date(text) != null

        private fun isTransaction(row: List<String>): Boolean =
            row.count(String::isNotEmpty) >= MIN_CELLS &&
                row.any { CsvAmount.parse(it) != null } &&
                row.any { date(it) != null }

        /** A column's [name] in words of its own: "TransactionDate" and "transaction_date" as "transaction date". */
        fun spaced(name: String): String = name.replace(HUMP, " ").replace(JOINT, " ")

        /** Only what mostly reads as columns' names is taken for them: a line about the card can name its holder. */
        private fun isNames(row: List<String>): Boolean {
            val named = row.count { COLUMN_NAME.containsMatchIn(spaced(it)) }
            return named >= MIN_NAMES &&
                named * 2 >= row.count(String::isNotEmpty) &&
                row.none { isFigure(it) || StatementScrubber.numbersMasked(it) != it }
        }

        private fun List<String>.padded(width: Int) = this + List(width - size) { "" }

        private fun requireSize(
            index: Int,
            row: Array<String>
        ) {
            if (index >= MAX_ROWS || row.size > MAX_COLUMNS || row.any { it.length > MAX_CELL }) {
                throw UnreadableStatementException("The file is too large for a card's transactions")
            }
        }

        /** The cells of [text]; none when it is not CSV. A quote left open is an [IOException] to opencsv. */
        private fun cells(text: String): List<List<String>> =
            try {
                CSVReaderBuilder(StringReader(text))
                    .withCSVParser(RFC4180ParserBuilder().build())
                    .build()
                    .use { reader ->
                        generateSequence { reader.readNext() }
                            .onEachIndexed(::requireSize)
                            .map { row -> row.map(String::trim) }
                            .toList()
                    }
            } catch (_: CsvException) {
                emptyList()
            } catch (_: IOException) {
                emptyList()
            }
    }
}