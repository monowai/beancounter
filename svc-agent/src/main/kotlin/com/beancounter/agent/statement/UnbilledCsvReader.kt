package com.beancounter.agent.statement

import java.math.BigDecimal
import java.time.LocalDate

/**
 * Turns a card's transactions in any bank's CSV into a [StatementProposal]. The model is shown the
 * columns' names and a few values of each, and says which column is which; every row is then read
 * here, so no amount passes through the model. Card numbers and amounts are masked in what it sees, and a column that
 * names the card holder is sent without values. What has not settled is left out, as it can still
 * change or be dropped, and so are payments to the card, points used as one included, as on a
 * statement ([StatementReader]).
 */
class UnbilledCsvReader(
    private val model: StatementModel
) {
    /**
     * [csv] as a proposal. Its card number and currency are null when the file does not say them:
     * the caller asks its user.
     *
     * @throws UnreadableStatementException when its columns cannot be told, it is in several
     * currencies, or it holds no transaction
     */
    fun read(csv: UnbilledCsv): StatementProposal {
        val columns = columns(csv)
        val rows = csv.rows.filter { columns.isSettled(it) }
        // Read as one, so that a date above the columns is in the same order as those of the rows.
        val printed = StatementDates.all(csv.heading + rows.map { columns.date.of(it) }, null)
        val dates = printed.drop(csv.heading.size)
        val charges = Charges.of(columns, rows)
        val dated =
            rows.zip(dates).mapNotNull { (row, date) ->
                // A row with neither a date nor an amount is a total or a note, not a transaction.
                val charge = charges.of(row)
                if (date == null && charge == null) return@mapNotNull null
                if (charge?.credit == true && columns.isPayment(row)) return@mapNotNull null
                columns.cardNumber.of(row)?.let(StatementScrubber::lastFour) to
                    line(columns, row, date, charge)
            }
        if (dated.none { (_, line) -> line.date != null && line.amount != null }) {
            throw UnreadableStatementException("No card transactions were found in the file")
        }
        val card = CsvHeading.lastFour(csv.heading)
        return StatementProposal(
            statementDate = printed.filterNotNull().max(),
            currency = currency(csv, columns, rows),
            cards =
                dated
                    .groupBy({ (lastFour, _) -> lastFour ?: card }, { (_, line) -> line })
                    .map { (lastFour, lines) -> StatementCard(lastFour = lastFour, lines = lines) },
            unbilled = true
        )
    }

    private fun columns(csv: UnbilledCsv): Columns {
        val question = CsvQuestion(csv).shown()
        val columns = model.answer(INSTRUCTION, question, Columns::class.java, "columns of card transactions")
        if (!columns.isUsable(csv.columns.size)) {
            throw UnreadableStatementException("The columns of the file could not be told apart")
        }
        return columns
    }

    private fun currency(
        csv: UnbilledCsv,
        columns: Columns,
        rows: List<List<String>>
    ): String? {
        val printed = rows.mapNotNull { columns.currency.of(it)?.uppercase() }.toSet()
        if (printed.size > 1) throw UnreadableStatementException("The file is in more than one currency")
        val names = listOfNotNull(columns.single, columns.debit).map(csv.columns::get)
        return printed.singleOrNull()?.takeIf(CsvHeading::isCurrency) ?: CsvHeading.currency(csv.heading, names)
    }

    private fun line(
        columns: Columns,
        row: List<String>,
        date: LocalDate?,
        charge: Charge?
    ): StatementLine {
        val printed = StatementScrubber.numbersMasked(columns.description.of(row).orEmpty())
        val foreign = FOREIGN.find(printed)
        val description = printed.replace(FOREIGN, "").replace(HOME, "")
        return StatementLine(
            date = date,
            printedDate = columns.date.of(row),
            description = description,
            merchantKey = MerchantKey.of(description),
            amount = charge?.amount,
            credit = charge?.credit == true,
            foreignCurrency = foreign?.groupValues?.get(1),
            foreignAmount = foreign?.groupValues?.get(2)?.let(CsvAmount::parse)
        )
    }

    /** An amount, never negative, and whether it is money back to the card. */
    private data class Charge(
        val amount: BigDecimal,
        val credit: Boolean
    )

    /**
     * How a row's amount is found: in its debit or its credit column, else in the one column of both.
     * That one prints purchases with either sign, as the bank likes: [negative] when more of its
     * amounts are than are not, payments left aside.
     */
    private class Charges(
        private val columns: Columns,
        private val negative: Boolean
    ) {
        fun of(row: List<String>): Charge? {
            if (!columns.isSplit) return amount(row, columns.single)?.let { Charge(it.abs(), isCredit(row)) }
            val back = amount(row, columns.credit)
            return back?.let { Charge(it.abs(), credit = true) }
                ?: amount(row, columns.debit)?.let { Charge(it.abs(), credit = it.signum() < 0) }
        }

        private fun isCredit(row: List<String>): Boolean =
            columns.direction.of(row)?.isIn(columns.creditValues)
                ?: (CsvAmount.isCredit(columns.single.of(row).orEmpty()) != negative)

        companion object {
            fun of(
                columns: Columns,
                rows: List<List<String>>
            ): Charges {
                val (minus, plus) =
                    rows
                        .filter { !columns.isPayment(it) && amount(it, columns.single) != null }
                        .partition { CsvAmount.isCredit(columns.single.of(it).orEmpty()) }
                return Charges(columns, negative = minus.size > plus.size)
            }

            /** Nothing is charged in a cell that prints zero, as some banks do in the column not used. */
            private fun amount(
                row: List<String>,
                column: Int?
            ): BigDecimal? = column.of(row)?.let(CsvAmount::parse)?.takeIf { it.signum() != 0 }
        }
    }

    /** The model's answer: the index of each column the file has, and what some of their values mean. */
    private data class Columns(
        val date: Int? = null,
        val description: Int? = null,
        val amount: Int? = null,
        val debit: Int? = null,
        val credit: Int? = null,
        val direction: Int? = null,
        val creditValues: List<String> = emptyList(),
        val currency: Int? = null,
        val cardNumber: Int? = null,
        val status: Int? = null,
        val pendingValues: List<String> = emptyList(),
        val type: Int? = null,
        val paymentValues: List<String> = emptyList()
    ) {
        /** Charges and money back are in columns of their own. */
        val isSplit get() = debit != null && credit != null && debit != credit

        /** The one column of every amount, when they are not. */
        val single get() = amount ?: debit

        fun isUsable(width: Int): Boolean =
            date != null &&
                description != null &&
                single != null &&
                listOfNotNull(date, description, amount, debit, credit, direction, currency, cardNumber, status, type)
                    .all { it in 0 until width }

        fun isSettled(row: List<String>): Boolean =
            status.of(row)?.let { !it.isIn(pendingValues) && !PENDING.containsMatchIn(it) } ?: true

        fun isPayment(row: List<String>): Boolean =
            type.of(row)?.isIn(paymentValues) == true ||
                listOfNotNull(type.of(row), description.of(row)).any(PAYMENT::containsMatchIn)
    }

    companion object {
        /** A charge made in another currency ends in it, "USD 2.18". */
        private val FOREIGN = Regex("""\s+(${TransactionRow.CURRENCY}) ([\d,]+\.\d+)$""")

        /** Where a charge at home was made, which a download can print and the statement does not. */
        private val HOME = Regex("""(?:\s+SINGAPORE)?(?:\s+SGP?)+$""")

        /** A status of what has not settled, whatever the model says of it. */
        private val PENDING = Regex("""\b(?:PENDING|AUTHORI[SZ]ED|PROCESSING|DECLINED)\b""", RegexOption.IGNORE_CASE)

        /** A credit worded so, in its type or description, pays the card, whatever the model says of it. */
        private val PAYMENT =
            Regex(
                """\bAUTO-?PAY\b|\bPAYMENT\b.*\b(?:THANK YOU|RECEIVED)\b|\bTHANK YOU\b.*\bPAYMENT\b|^PAYMENT$|""" +
                    """\bLOYALTY\b|\b(?:OFFSET|PAID|PAY|REDEEM\w*|REDEMPTION)\b.*\b(?:POINTS|REWARDS)\b""",
                RegexOption.IGNORE_CASE
            )

        /** This column's cell in [row]; null when there is no such column or it is blank there. */
        private fun Int?.of(row: List<String>): String? = this?.let(row::get)?.ifBlank { null }

        private fun String.isIn(values: List<String>) = values.any { it.trim().equals(this, ignoreCase = true) }

        val INSTRUCTION =
            """
            You are shown the columns of a CSV file of credit card transactions, which a bank lets a card holder download.
            The JSON that follows gives each column's index, its name (blank when the file does not name it) and some of its values.
            Every digit of an amount is shown as ${CsvQuestion.HIDDEN}, its sign and currency as they are.
            Say which column is which. Reply with JSON only, in this shape:
            {"date": number, "description": number, "amount": number | null, "debit": number | null, "credit": number | null,
             "direction": number | null, "creditValues": [string], "currency": number | null, "cardNumber": number | null,
             "status": number | null, "pendingValues": [string], "type": number | null, "paymentValues": [string]}
            Each number is a column's index, or null when the file has no such column. Never guess a column that is not there.
            date is when the transaction was made. Of several dates it is the transaction date, not the posting date.
            description is the merchant's name or what the transaction was.
            amount is the one column that holds every charge in the card's own currency. debit and credit are used in its place when charges and money back are in columns of their own.
            Never give a column of a foreign or original amount, a balance or a limit as the amount.
            direction is a column that says of each row whether it is a debit or a credit, and creditValues its values that mean a credit.
            currency is the currency of the amount, never of a foreign or original amount.
            cardNumber is a column that holds the card's number or its last digits.
            status is a column that says whether a transaction has settled, and pendingValues its values that mean it has not, such as "Pending".
            type is a column that says what kind of transaction each is, and paymentValues its values that mean the holder paid the card's bill, with points or rewards used to pay it included.
            A purchase, a fee, a refund and a cash rebate are never a payment.
            Give each value exactly as shown.
            """.trimIndent()
    }
}