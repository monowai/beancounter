package com.beancounter.agent.statement

/** What the model is shown of an [UnbilledCsv]: its columns, each with some of its values. */
internal object CsvQuestion {
    /** A column with no more values than this names kinds of rows: all are shown, as each can mean something. */
    private const val KINDS = 12
    private const val SAMPLES = 5

    /** A column that names or reaches the card holder, however it is spelt. */
    private val PERSONAL =
        Regex("""name|owner|user|holder|member|customer|address|e ?mail|phone|mobile""", RegexOption.IGNORE_CASE)

    /** What makes a name one of the transaction's: "Merchant name". */
    private val OF_TRANSACTION = Regex("""merchant|payee|supplier|transaction|description""", RegexOption.IGNORE_CASE)

    /** "Dr", "SGD": too short to be anyone's name in full. */
    private const val CODE_LENGTH = 3
    private val HUMP = Regex("""(?<=[a-z])(?=[A-Z])""")
    private val JOINT = Regex("""[_\-.]+""")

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

    /**
     * By its name; or, in a column without one, by being words other than what the transactions were.
     * Those differ from row to row the most. When two columns do so alike, neither is taken for them.
     */
    private fun isPersonal(
        csv: UnbilledCsv,
        index: Int
    ): Boolean {
        val name = csv.columns[index].replace(HUMP, " ").replace(JOINT, " ")
        if (name.isNotBlank()) return PERSONAL.containsMatchIn(name) && !OF_TRANSACTION.containsMatchIn(name)
        val words = words(csv, index)
        return words > 0 &&
            csv.columns.indices.any { it != index && csv.columns[it].isBlank() && words(csv, it) >= words }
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