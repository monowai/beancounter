package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import com.opencsv.CSVReaderBuilder
import com.opencsv.RFC4180ParserBuilder
import com.opencsv.exceptions.CsvException
import java.io.IOException
import java.io.StringReader

/**
 * The CSV of a card's transactions that DBS lets its holder download before the statement is
 * made: a heading (card number, date, credit limit), then a row per transaction. Its columns are
 * known, so it is read here and no model sees it. Only what has settled is read, as a pending
 * amount can still change or be dropped. Payments to the card, points used as one included, are
 * no lines, as on a statement ([StatementReader]).
 */
internal object UnbilledCsv {
    private const val ISSUER = "DBS"
    private const val CARD = "Card Transaction Details For:"
    private const val AS_AT = "Transactions as at:"
    private const val LIMIT = "Credit Limit:"
    private const val DATE = "Transaction Date"
    private const val DESCRIPTION = "Transaction Description"
    private const val TYPE = "Transaction Type"
    private const val STATUS = "Transaction Status"
    private const val DEBIT = "Debit Amount"
    private const val CREDIT = "Credit Amount"
    private const val BYTE_ORDER_MARK = "\uFEFF"
    private val COLUMNS = listOf(DATE, DESCRIPTION, TYPE, STATUS, DEBIT, CREDIT)
    private val PAYMENTS = setOf("PAYMENT", "LOYALTY & REWARDS")

    private val CURRENCY = Regex("""^(?:${TransactionRow.CURRENCY})\b""")

    /** A charge made in another currency ends in it, "USD 2.18". */
    private val FOREIGN = Regex("""\s+(${TransactionRow.CURRENCY}) ([\d,]+\.\d+)$""")

    /** Where a charge at home was made, which this file prints and the statement does not. */
    private val HOME = Regex("""(?:\s+SINGAPORE)?(?:\s+SGP?)+$""")

    /**
     * [bytes] as a card's unbilled transactions; null when they are not this file.
     *
     * @throws UnreadableStatementException when it does not say its date or currency, or holds no transaction
     */
    fun read(bytes: ByteArray): StatementProposal? {
        val rows = rows(bytes.toString(Charsets.UTF_8).removePrefix(BYTE_ORDER_MARK))
        val header = rows.indexOfFirst { it.containsAll(COLUMNS) }
        if (header < 0) return null
        val heading = rows.take(header).filter { it.size > 1 }.associate { it[0] to it[1] }
        val statementDate = heading[AS_AT]?.let { StatementDates.named(it, null) }
        val currency = heading[LIMIT]?.let(CURRENCY::find)?.value
        if (statementDate == null || currency == null) {
            throw UnreadableStatementException("The file does not say its date or its currency")
        }
        val lines =
            rows
                .drop(header + 1)
                .map { rows[header].zip(it).toMap() }
                .filter { it[STATUS].equals("Settled", ignoreCase = true) && it[TYPE] !in PAYMENTS }
                .map(::line)
        if (lines.isEmpty()) throw UnreadableStatementException("No card transactions were found in the file")
        return StatementProposal(
            issuer = ISSUER,
            statementDate = statementDate,
            currency = currency,
            cards = listOf(StatementCard(lastFour = heading[CARD]?.let(StatementScrubber::lastFour), lines = lines)),
            unbilled = true
        )
    }

    /** The cells of [text]; none when it is not CSV. A quote left open is an [IOException] to opencsv. */
    private fun rows(text: String): List<List<String>> =
        try {
            CSVReaderBuilder(StringReader(text))
                .withCSVParser(RFC4180ParserBuilder().build())
                .build()
                .use { reader -> reader.readAll().map { row -> row.map(String::trim) } }
        } catch (_: CsvException) {
            emptyList()
        } catch (_: IOException) {
            emptyList()
        }

    private fun line(row: Map<String, String>): StatementLine {
        val printed = StatementScrubber.numbersMasked(row[DESCRIPTION].orEmpty())
        val foreign = FOREIGN.find(printed)
        val description = printed.replace(FOREIGN, "").replace(HOME, "")
        val credit = row[CREDIT]?.let(PrintedNumber::parse)
        return StatementLine(
            date = row[DATE]?.let { StatementDates.named(it, null) },
            printedDate = row[DATE],
            description = description,
            merchantKey = MerchantKey.of(description),
            amount = credit ?: row[DEBIT]?.let(PrintedNumber::parse),
            credit = credit != null,
            foreignCurrency = foreign?.groupValues?.get(1),
            foreignAmount = foreign?.groupValues?.get(2)?.let(PrintedNumber::parse)
        )
    }
}