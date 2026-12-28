package com.beancounter.agent.statement

/** What the model is shown of an [UnbilledCsv]: its columns, each with some of its values. */
internal object CsvQuestion {
    /** A column with no more values than this names kinds of rows: all are shown, as each can mean something. */
    private const val KINDS = 12
    private const val SAMPLES = 5

    /** A column that names or reaches the card holder. "Merchant name" is not one. */
    private val PERSONAL =
        Regex(
            """\b(?:holder|member|customer|user|address|e-?mail|phone|mobile)\b|\baccount name\b""",
            RegexOption.IGNORE_CASE
        )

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
                PERSONAL.containsMatchIn(name) -> emptyList()
                values.size <= KINDS -> values
                else -> values.take(SAMPLES)
            }
        return mapOf("index" to index, "name" to name, "values" to shown.map(StatementScrubber::numbersMasked))
    }
}