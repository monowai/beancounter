package com.beancounter.agent.statement

/**
 * What the model is shown of an [UnbilledCsv]: its columns, each with some of its values. An amount
 * keeps its sign, currency and length, with every digit a [HIDDEN].
 */
internal class CsvQuestion(
    private val csv: UnbilledCsv
) {
    /** The different values of each column. */
    private val values =
        csv.columns.indices.map { index ->
            csv.rows
                .map { it[index] }
                .filter(String::isNotEmpty)
                .distinct()
        }

    /** How many different values of each column are words: no date, amount or code. */
    private val words by lazy {
        values.map { column ->
            column.count { it.length > CODE_LENGTH && it.any(Char::isLetter) && !UnbilledCsv.isFigure(it) }
        }
    }

    fun shown(): Map<String, Any> = mapOf("columns" to csv.columns.mapIndexed(::column))

    private fun column(
        index: Int,
        name: String
    ): Map<String, Any> {
        val shown = if (isPersonal(index)) emptyList() else values[index].map(::masked).distinct()
        return mapOf(
            "index" to index,
            "name" to StatementScrubber.numbersMasked(name),
            "values" to if (shown.size <= KINDS) shown else shown.take(SAMPLES)
        )
    }

    /** [value] without a whole card number, or the digits of an amount, one within its words included. */
    private fun masked(value: String): String {
        val masked = StatementScrubber.numbersMasked(value)
        return when {
            UnbilledCsv.date(masked) != null -> masked
            CsvAmount.parse(masked) != null -> masked.replace(DIGIT, HIDDEN)
            else -> masked.replace(FIGURE) { if (CENTS in it.value) it.value.replace(DIGIT, HIDDEN) else it.value }
        }
    }

    private fun isPersonal(index: Int): Boolean =
        UnbilledCsv.spaced(csv.columns[index]).let { if (it.isBlank()) isUnknown(index) else isPersonal(it) }

    private fun isPersonal(name: String): Boolean =
        PERSONAL.containsMatchIn(name) || (NAME.containsMatchIn(name) && !OF_MERCHANT.containsMatchIn(name))

    /**
     * Whether a column without a name holds words that can be the holder's: where other columns have names,
     * or all its rows say the same; else unless its words differ the most, as what the transactions were do.
     */
    private fun isUnknown(index: Int): Boolean {
        val repeated = csv.rows.size > 1 && values[index].size == 1
        return words[index] > 0 &&
            (
                repeated ||
                    csv.columns.any(String::isNotBlank) ||
                    words.withIndex().any { (other, count) -> other != index && count >= words[index] }
            )
    }

    companion object {
        /** What the model sees for each digit of an amount. */
        const val HIDDEN = "9"

        /** A column with no more values than this names kinds of rows: all are shown, as each can mean something. */
        private const val KINDS = 12
        private const val SAMPLES = 5

        /** "Dr", "SGD": too short to be anyone's name in full. */
        private const val CODE_LENGTH = 3
        private val DIGIT = Regex("""\d""")

        /** A whole figure, taken in one run so that a long one costs no more than its length. */
        private val FIGURE = Regex("""\d[\d.,]*+""")

        /** What makes a figure an amount, however its thousands and cents are parted. */
        private val CENTS = Regex("""[.,]\d{1,2}(?!\d)""")

        /** A column that names or reaches the card holder, however it is spelt. */
        private val PERSONAL =
            Regex("""owner|user|holder|member|customer|address|e ?mail|phone|mobile""", RegexOption.IGNORE_CASE)

        /** A name is the holder's unless it says it is the merchant's. */
        private val NAME = Regex("name", RegexOption.IGNORE_CASE)
        private val OF_MERCHANT =
            Regex("""\b(?:merchant|payee|supplier|transaction) name\b""", RegexOption.IGNORE_CASE)
    }
}