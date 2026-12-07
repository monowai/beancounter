package com.beancounter.agent.statement

/**
 * A merchant's name as a statement prints it, without what a bank prints beside it: the same
 * merchant gets the same key on every line and every statement, so it is asked about once and
 * a rule set for it holds next time.
 */
object MerchantKey {
    /** A token with this many digits is a reference, a phone number or a branch, not part of a name. */
    private const val REFERENCE_DIGITS = 3
    private val WHITESPACE = Regex("\\s+")

    /** Two letters ending the description: the country the charge was made in. */
    private val COUNTRY = Regex("[A-Z]{2}")

    fun of(description: String): String {
        val tokens =
            description
                .uppercase()
                .replace('*', ' ')
                .split(WHITESPACE)
                .filter { it.any(Char::isLetterOrDigit) && it.count(Char::isDigit) < REFERENCE_DIGITS }
        val named = if (tokens.size > 1 && COUNTRY.matches(tokens.last())) tokens.dropLast(1) else tokens
        return named.joinToString(" ")
    }
}