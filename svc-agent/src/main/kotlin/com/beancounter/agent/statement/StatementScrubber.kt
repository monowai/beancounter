package com.beancounter.agent.statement

/**
 * A statement page's text with what identifies the card holder taken out, before any model
 * sees it. A card or account number is masked to its last four digits, which is all the reader
 * keeps of it; an email address and an identity card number go; and a page keeps only the lines
 * a read needs: those that print a date, an amount, a masked number, a statement heading or the
 * currency over a column. The
 * name and address block prints none of these, so it is never sent; a number in an address that
 * reads like a date (10/12) keeps its line only when the line is nothing but a date. Off a line
 * that is not a transaction go a name after a title (MR, MS…), as a two-column layout can put it
 * beside a heading, the words printed before a masked number, as a card's embossed name is, and
 * an address.
 * A bank prints the payee under the transaction, so a [StatementKind.BANK] page also keeps up to
 * [CONTINUED] lines after one, without a titled name, a policy number, a payment reference or a
 * street numbered with a slash. They end at a heading, a balance or a line known as an address, so
 * no more of an address block is kept after one, nor any of it before the first transaction.
 * A name with no title, or a town, straight under a transaction reads as its payee, and is kept.
 */
object StatementScrubber {
    internal const val MARK =
        "${PrintedBalance.CREDIT_MARK}|${PrintedBalance.DEBIT_MARK}|${PrintedBalance.OVERDRAFT_MARK}"

    /** An amount with cents, and the mark that can be printed against it. */
    internal const val CENTS = """\d\.\d{2}(?i:$MARK)?\b"""

    /** A line that starts with a date (15 OCT, 15/10, 2026-10-15) and prints an amount with cents. */
    val TRANSACTION =
        Regex("""(?m)^\s*(\d{1,2}[ /.-](\p{L}{3}|\d{1,2})|\d{4}-\d{2}-\d{2})\b.*$CENTS""")

    internal const val MASK = "XXXX"
    internal const val LAST_FOUR = 4

    /** How many lines a bank prints under a transaction. */
    private const val CONTINUED = 3

    /** Fewer digits or masks than this is not a card or account number. */
    private const val NUMBER_LENGTH = 9

    /** Groups of three or more digits or masks, joined by a space or dash, optionally ending in a short check group. */
    private val NUMBER =
        Regex("""(?<![\p{L}\d.,/-])[\dXx*•]{3,}(?:[ -][\dXx*•]{3,})*(?:-\d{1,2})?(?![\p{L}\d]|[.,/-]\d)""")
    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(?:\.[\w-]+)+""")

    /** A Singapore NRIC or FIN, printed whole or with its digits masked. */
    private val IDENTITY = Regex("""\b[STFGM][\dX*•]{7}[A-Z]\b""")
    private val TITLED_NAME =
        Regex(
            """\b(?:MR|MRS|MS|MISS|MDM|DR)\.?""" +
                """(?:\s+(?!(?:STATEMENT|PAYMENT|DUE|DATE|TOTAL|CARD)\b)[\p{Lu}'-]+\b){1,3}"""
        )

    internal const val MONTH =
        "JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUNE?|JULY?|AUG(?:UST)?|" +
            "SEP(?:T(?:EMBER)?)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?"
    private val DATE =
        Regex("""\b\d{1,2} ?(?:$MONTH)\b|\b(?:$MONTH) \d{1,2}\b|\b\d{4}-\d{2}-\d{2}\b""", RegexOption.IGNORE_CASE)

    /** A day and month in figures (15/10), which an address can print too. */
    private val NUMERIC_DATE = Regex("""(?<![#\d])\b(?:0?[1-9]|[12]\d|3[01])[/.](?:0?[1-9]|1[0-2])\b""")
    private val WEEKDAY =
        Regex("""\b(?:MON|TUE|TUES|WED|THU|THUR|THURS|FRI|SAT|SUN)(?:DAY)?\b,?""", RegexOption.IGNORE_CASE)
    private val LETTER = Regex("""\p{L}""")
    private val AMOUNT = Regex(CENTS)
    private val CARD = Regex("""\bCARD\b""", RegexOption.IGNORE_CASE)
    private val MASKED = Regex("""$MASK\d{$LAST_FOUR}""")

    /** Words of letters alone printed just before a masked number, other than a month: a card's embossed name. */
    private val BEFORE_MASKED =
        Regex(
            """(?<![\p{L}\d'.-])(?:(?!(?:$MONTH)\b)[\p{L}'.-]+\s+)+(?=$MASK\d{$LAST_FOUR})""",
            RegexOption.IGNORE_CASE
        )
    private val HEADING = Regex("""\b(?:STATEMENT|DUE|TOTAL|BANK|CURRENCY|AMOUNT)\b""", RegexOption.IGNORE_CASE)

    /** Words that head a column of transactions. */
    private const val COLUMN =
        "TRANSACTION|VALUE|DATE|DESCRIPTION|PARTICULARS|WITHDRAWALS?|DEPOSITS?|DEBIT|CREDIT|BALANCE"

    /** A currency over the columns, printed with nothing but their headings: often the only place it is. */
    private val CURRENCY_HEADING =
        Regex(
            """^(?=.*\b(?:${TransactionRow.CURRENCY})\b)""" +
                """(?:(?:(?i:$COLUMN)|\(?(?:${TransactionRow.CURRENCY})\)?)(?:\s+|$))+$"""
        )

    /** An opening, closing or carried balance, dated or not: no payee is printed under it. */
    private val BALANCE =
        Regex(
            """\b(?:OPENING|CLOSING|ENDING) BALANCE\b|\b(?:CARRIED|BROUGHT) FORWARD\b|\b[BC]/F\b""",
            RegexOption.IGNORE_CASE
        )

    private const val STREET =
        """\b(?:STREET|ST|ROAD|RD|AVENUE|AVE|DRIVE|LANE|CRESCENT|CLOSE|WAY)\b(?: \d{1,3}\b)?"""

    /** A line of an address: a unit number, a postcode after the country, or a numbered street. */
    private val ADDRESS =
        Regex(
            """#\d{1,3}-\d{1,5}\b|\bSINGAPORE \d{6}\b|""" +
                """^(?:BLK )?\d{1,5}[A-Z]? (?!(?:$MONTH)\b).*?$STREET""",
            RegexOption.IGNORE_CASE
        )

    /** A street numbered with a slash (10/12), which reads as a date where no transaction is above it. */
    private val SLASHED_STREET =
        Regex("""^\d{1,5}[A-Z]?/\d{1,5}[A-Z]? [\p{L}' .-]+?$STREET""", RegexOption.IGNORE_CASE)

    /** A policy number, payment reference or company number: letters with five or more digits. */
    private val REFERENCE =
        Regex("""\b(?=[A-Z]*\d)(?=\d*[A-Z])(?:[A-Z]*\d){5,}[A-Z]*\b""", RegexOption.IGNORE_CASE)

    /** The same in figures alone. Only under a transaction, where no amount or date is printed. */
    private val FIGURES = Regex("""\b\d{5,}\b""")

    /** What is taken off a line under a transaction, and off any other line that is not one. */
    private val PAYEE_IDENTITY = listOf(TITLED_NAME, REFERENCE, FIGURES, SLASHED_STREET)
    private val HOLDER_IDENTITY = listOf(TITLED_NAME, BEFORE_MASKED, ADDRESS)

    /** Under a transaction, a line that prints one of these is not its payee, and ends it. */
    private val NOT_PAYEE = listOf(HEADING, ADDRESS)

    /** A line is sent when it prints one of these; the name and address block prints none. */
    private val NEEDED = listOf(AMOUNT, DATE, MASKED, HEADING, CURRENCY_HEADING)

    fun scrub(
        text: String,
        kind: StatementKind = StatementKind.CARD
    ): String {
        val continuing = if (kind == StatementKind.BANK) CONTINUED else 0
        val kept = mutableListOf<String>()
        var started = false
        var left = 0
        text.lines().map { numbersMasked(it).trim() }.forEach { line ->
            val transaction = TRANSACTION.containsMatchIn(line)
            val ends = endsPayee(line, transaction)
            val continued = left > 0 && !ends && !transaction
            val scrubbed = identityRemoved(line, transaction, continued)
            if (continued || isNeeded(scrubbed)) kept += scrubbed
            started = started || transaction
            left =
                when {
                    ends -> 0
                    started && printsAmount(line) -> continuing
                    else -> left - 1
                }
        }
        return kept.filter(String::isNotEmpty).joinToString("\n")
    }

    /** [text] with each card or account number masked to its last four, each email and identity number gone. */
    fun numbersMasked(text: String): String =
        NUMBER.replace(text.replace(IDENTITY, "")) { maskedNumber(it.value) }.replace(EMAIL, "")

    fun printsAmount(line: String): Boolean = AMOUNT.containsMatchIn(line)

    /**
     * A scrubbed line that starts a card: it names a card and prints its masked number, and no
     * amount, as a payment that names a card does. A heading printed over two lines, or with a
     * balance beside it, is not known as one: its page is read whole.
     */
    fun isCardHeading(line: String): Boolean =
        CARD.containsMatchIn(line) && MASKED.containsMatchIn(line) && !printsAmount(line)

    /** Nothing under [line] is a payee: it is a balance, a heading or an address. */
    private fun endsPayee(
        line: String,
        transaction: Boolean
    ): Boolean = BALANCE.containsMatchIn(line) || (!transaction && NOT_PAYEE.any { it.containsMatchIn(line) })

    private fun identityRemoved(
        line: String,
        transaction: Boolean,
        continued: Boolean
    ): String {
        val patterns =
            when {
                transaction -> emptyList()
                continued -> PAYEE_IDENTITY
                else -> HOLDER_IDENTITY
            }
        return patterns.fold(line) { left, pattern -> left.replace(pattern, "") }.trim()
    }

    private fun maskedNumber(number: String): String {
        if (number.count { it != ' ' && it != '-' } < NUMBER_LENGTH) return number
        return MASK + lastFour(number).orEmpty()
    }

    /** The last four digits of a card or account number however it is printed, or null with fewer. */
    fun lastFour(number: String): String? =
        number.filter(Char::isDigit).takeIf { it.length >= LAST_FOUR }?.takeLast(LAST_FOUR)

    private fun isNeeded(line: String) = NEEDED.any { it.containsMatchIn(line) } || isNumericDate(line)

    /** A date heading in figures: a line with nothing but the date, and perhaps its weekday. */
    private fun isNumericDate(line: String) =
        NUMERIC_DATE.containsMatchIn(line) &&
            !LETTER.containsMatchIn(NUMERIC_DATE.replace(WEEKDAY.replace(line, ""), ""))
}