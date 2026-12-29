package com.beancounter.agent.statement

/** The card and account numbers a statement prints: found in its text, masked for the model, and told apart. */
object AccountNumbers {
    internal const val LAST_FOUR = 4

    /** Fewer digits or masks than this is not known for a card or account number in a text. */
    private const val LENGTH = 9

    /** Fewer digits than this is part of an account number, such as its last four. */
    private const val WHOLE_LENGTH = 7

    /** An account number that starts with a two digit bank: 00-0000-0000000-00, as New Zealand prints it. */
    private const val BANK_FIRST = """\d{2}[ -]\d{4}[ -]\d{7}[ -]\d{2,3}"""

    /** Groups of three or more digits or masks, joined by a space or dash, optionally ending in a short check group. */
    private const val GROUPED = """[\dXx*•]{3,}(?:[ -][\dXx*•]{3,})*(?:-\d{1,2})?"""
    private val NUMBER =
        Regex("""(?<![\p{L}\d.,/-])(?:$BANK_FIRST|$GROUPED)(?![\p{L}\d]|[.,/-]\d)""")

    /** [text] with each number masked to its last four digits. */
    fun masked(text: String): String =
        NUMBER.replace(text) {
            if (isLong(it.value)) StatementScrubber.MASK + lastFour(it.value).orEmpty() else it.value
        }

    /** The numbers [text] prints whole, as printed: of those [masked] masks. */
    fun whole(text: String): List<String> =
        NUMBER
            .findAll(text)
            .map { it.value }
            .filter { isWhole(it) && isLong(it) }
            .toList()

    /**
     * The whole number of the account the model calls [given]. The model is sent a PDF's numbers masked, so it is
     * the one of [printed] that ends the same; null when two do. A number the model was shown whole, as one in an
     * image or too short to be masked, is taken as given.
     */
    fun wholeOf(
        given: String,
        printed: List<String>
    ): String? {
        if (isWhole(given) && given.count(Char::isDigit) >= WHOLE_LENGTH) return given
        val lastFour = lastFour(given) ?: return null
        return printed
            .filter { lastFour(it) == lastFour }
            .distinctBy { it.filter(Char::isDigit) }
            .singleOrNull()
    }

    /** The last four digits of a card or account number however it is printed, or null with fewer. */
    fun lastFour(number: String): String? =
        number.filter(Char::isDigit).takeIf { it.length >= LAST_FOUR }?.takeLast(LAST_FOUR)

    private fun isLong(number: String) = number.count { it != ' ' && it != '-' } >= LENGTH

    /** [number] is printed with none of its digits masked. */
    private fun isWhole(number: String) = number.all { it.isDigit() || it == ' ' || it == '-' }
}