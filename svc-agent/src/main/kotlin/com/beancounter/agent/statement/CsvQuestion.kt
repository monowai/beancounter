package com.beancounter.agent.statement

/** What the model is shown of an [UnbilledCsv]: its columns, each with some of its values. */
internal object CsvQuestion {
    /** A column with no more values than this names kinds of rows: all are shown, as each can mean something. */
    private const val KINDS = 12
    private const val SAMPLES = 5

    /** A column that names or reaches the card holder, however it is spelt. "Merchant name" is not one. */
    private val PERSONAL =
        Regex(
            """holder|member|customer|\buser\b|address|e ?mail|phone|mobile|""" +
                """\b(?:account|full|first|last|given|family) ?name\b|\bsurname\b|\bname on\b|^name$""",
            RegexOption.IGNORE_CASE
        )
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
                isPersonal(name, values, csv.rows.size) -> emptyList()
                values.size <= KINDS -> values
                else -> values.take(SAMPLES)
            }
        return mapOf(
            "index" to index,
            "name" to StatementScrubber.numbersMasked(name),
            "values" to shown.map(StatementScrubber::numbersMasked)
        )
    }

    /** By its name, or in a column without one, by words that are the same on every row, as a holder's name is. */
    private fun isPersonal(
        name: String,
        values: List<String>,
        rows: Int
    ): Boolean =
        if (name.isBlank()) {
            rows > 1 && values.singleOrNull()?.any(Char::isLetter) == true
        } else {
            PERSONAL.containsMatchIn(name.replace(HUMP, " ").replace(JOINT, " "))
        }
}