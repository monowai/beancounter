package com.beancounter.agent.statement

/** What the model is shown of an [UnbilledCsv]: its columns, each with some of its values. */
internal object CsvQuestion {
    /** A column with no more values than this names kinds of rows: all are shown, as each can mean something. */
    private const val KINDS = 12
    private const val SAMPLES = 5

    /** A column that names or reaches the card holder, however it is spelt. */
    private val PERSONAL =
        Regex("""owner|user|holder|member|customer|address|e ?mail|phone|mobile""", RegexOption.IGNORE_CASE)

    /** A name is the holder's unless it says it is the merchant's. */
    private val NAME = Regex("name", RegexOption.IGNORE_CASE)
    private val OF_MERCHANT = Regex("""\b(?:merchant|payee|supplier|transaction) name\b""", RegexOption.IGNORE_CASE)

    /** "Dr", "SGD": too short to be anyone's name in full. */
    private const val CODE_LENGTH = 3

    fun of(csv: UnbilledCsv): Map<String, Any> =
        mapOf("columns" to csv.columns.mapIndexed { index, name -> column(csv, index, name) })

    private fun column(
        csv: UnbilledCsv,
        index: Int,
        name: String
    ): Map<String, Any> {
        val values =
            csv.rows
                .map { it[index] }
                .filter(String::isNotEmpty)
                .distinct()
        val shown =
            when {
                isPersonal(csv, index) -> emptyList()
                values.size <= KINDS -> values
                else -> values.take(SAMPLES)
            }
        return mapOf(
            "index" to index,
            "name" to StatementScrubber.numbersMasked(name),
            "values" to shown.map(StatementScrubber::numbersMasked)
        )
    }

    private fun isPersonal(
        csv: UnbilledCsv,
        index: Int
    ): Boolean =
        UnbilledCsv.spaced(csv.columns[index]).let { if (it.isBlank()) isUnknown(csv, index) else isPersonal(it) }

    private fun isPersonal(name: String): Boolean =
        PERSONAL.containsMatchIn(name) || (NAME.containsMatchIn(name) && !OF_MERCHANT.containsMatchIn(name))

    /**
     * Whether a column without a name holds words that can be the holder's: where other columns have names,
     * or all its rows say the same; else unless its words differ the most, as what the transactions were do.
     */
    private fun isUnknown(
        csv: UnbilledCsv,
        index: Int
    ): Boolean {
        val words = words(csv, index)
        val repeated =
            csv.rows.size > 1 && csv.rows
                .map { it[index] }
                .filter(String::isNotEmpty)
                .distinct()
                .size == 1
        return words > 0 &&
            (
                repeated ||
                    csv.columns.any(String::isNotBlank) ||
                    csv.columns.indices.any { it != index && words(csv, it) >= words }
            )
    }

    /** How many different values of the column are words: no date, amount or code. */
    private fun words(
        csv: UnbilledCsv,
        index: Int
    ): Int =
        csv.rows
            .map { it[index] }
            .distinct()
            .count { value ->
                value.length > CODE_LENGTH &&
                    value.any(Char::isLetter) &&
                    UnbilledCsv.date(value) == null &&
                    CsvAmount.parse(value) == null
            }
}