package com.beancounter.agent.statement

/**
 * A statement page's text with what identifies the card holder taken out, before any model
 * sees it. A card or account number is masked to its last four digits, which is all the reader
 * keeps of it; an email address goes; and a page keeps only the lines a read needs: those that
 * print a date, an amount, a masked number or a statement heading. The name and address block
 * prints none of these, so it is never sent. A name after a title (MR, MS…) is taken off a line
 * that is kept for a heading, as a two-column layout can put it there.
 */
object StatementScrubber {
    /** A line that starts with a date (15 OCT, 15/10, 2026-10-15) and prints an amount with cents. */
    val TRANSACTION =
        Regex("""(?m)^\s*(\d{1,2}[ /.-](\p{L}{3}|\d{1,2})|\d{4}-\d{2}-\d{2})\b.*\d\.\d{2}\b""")

    private const val MASK = "XXXX"
    private const val LAST_FOUR = 4

    /** Fewer digits or masks than this is not a card or account number. */
    private const val NUMBER_LENGTH = 9

    /** Groups of three or more digits or masks, joined by a space or dash, optionally ending in a short check group. */
    private val NUMBER =
        Regex("""(?<![\p{L}\d.,/-])[\dXx*•]{3,}(?:[ -][\dXx*•]{3,})*(?:-\d{1,2})?(?![\p{L}\d]|[.,/-]\d)""")
    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(?:\.[\w-]+)+""")
    private val TITLED_NAME =
        Regex(
            """\b(?:MR|MRS|MS|MISS|MDM|DR)\.?""" +
                """(?:\s+(?!(?:STATEMENT|PAYMENT|DUE|DATE|TOTAL|CARD)\b)[\p{Lu}'-]+\b){1,3}"""
        )

    private const val MONTH =
        "JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUNE?|JULY?|AUG(?:UST)?|" +
            "SEP(?:T(?:EMBER)?)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?"
    private val DATE =
        Regex(
            """\b\d{1,2} ?(?:$MONTH)\b|\b(?:$MONTH) \d{1,2}\b""" +
                """|(?<![#\d])\b(?:0?[1-9]|[12]\d|3[01])[/.](?:0?[1-9]|1[0-2])\b|\b\d{4}-\d{2}-\d{2}\b""",
            RegexOption.IGNORE_CASE
        )
    private val AMOUNT = Regex("""\d\.\d{2}\b""")
    private val MASKED = Regex("""$MASK\d{$LAST_FOUR}""")
    private val HEADING = Regex("""\b(?:STATEMENT|DUE|TOTAL|BANK|CURRENCY|AMOUNT)\b""", RegexOption.IGNORE_CASE)

    /** A line is sent when it prints one of these; the name and address block prints none. */
    private val NEEDED = listOf(AMOUNT, DATE, MASKED, HEADING)

    fun scrub(text: String): String =
        text
            .lines()
            .map(::masked)
            .filter(::isNeeded)
            .joinToString("\n")

    /** [text] with each card or account number masked to its last four, and each email gone. */
    fun numbersMasked(text: String): String = NUMBER.replace(text) { maskedNumber(it.value) }.replace(EMAIL, "")

    private fun masked(line: String): String {
        val numbered = numbersMasked(line)
        val named = if (TRANSACTION.containsMatchIn(numbered)) numbered else numbered.replace(TITLED_NAME, "")
        return named.trim()
    }

    private fun maskedNumber(number: String): String {
        if (number.count { it != ' ' && it != '-' } < NUMBER_LENGTH) return number
        return MASK + lastFour(number).orEmpty()
    }

    /** The last four digits of a card or account number however it is printed, or null with fewer. */
    fun lastFour(number: String): String? =
        number.filter(Char::isDigit).takeIf { it.length >= LAST_FOUR }?.takeLast(LAST_FOUR)

    private fun isNeeded(line: String) = NEEDED.any { it.containsMatchIn(line) }
}