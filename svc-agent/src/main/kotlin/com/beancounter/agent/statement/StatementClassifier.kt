package com.beancounter.agent.statement

/**
 * One of the caller's spending categories.
 *
 * @property name the category's name, as the caller holds it
 * @property description what belongs in it, when the caller has said
 */
data class SpendCategory(
    val name: String,
    val description: String? = null
)

/** The caller's [categories] that have a name, found by the name a model gives. */
internal class SpendCategories(
    categories: List<SpendCategory>
) {
    private val byName = categories.filter { it.name.isNotBlank() }.associateBy { it.name.lowercase() }

    /** Each name in whole words, the longest first. */
    private val inWords by lazy {
        byName.values
            .map { it.name }
            .sortedByDescending { it.length }
            .associateWith(::wholeWords)
    }

    /** The caller's own name for the category the model [answered]; null when they have no such category. */
    fun named(answered: String?): String? = answered?.let { byName[it.trim().lowercase()]?.name }

    /** The caller's category that [printed] names in whole words, "Dad" in "Dad OCBC"; the longest when several are. */
    fun namedIn(printed: String): String? =
        inWords.entries.firstOrNull { (_, words) -> words.containsMatchIn(printed) }?.key

    private fun wholeWords(name: String) =
        Regex("""(?<![\p{L}\d])${Regex.escape(name.trim())}(?![\p{L}\d])""", RegexOption.IGNORE_CASE)
}

/**
 * Puts a statement's lines in the caller's categories: names each merchant and picks the
 * category its spending belongs in, or none. One question per statement, each merchant asked
 * about once, with only its printed descriptions: no amounts, dates or card digits. What comes
 * back is a suggestion for the user to confirm, never a decision.
 */
class StatementClassifier(
    private val model: StatementModel
) {
    /**
     * [proposal] with each line's merchant and category, where the model knew them. A category
     * is one of [categories] or null. A line with no merchant text is never asked about. A
     * reply that cannot be read, or no reply at all, leaves every line unplaced rather than
     * losing the read.
     */
    fun classify(
        proposal: StatementProposal,
        categories: List<SpendCategory>
    ): StatementProposal {
        val printed =
            proposal.cards
                .flatMap { it.lines }
                .filter { it.merchantKey.isNotBlank() }
                .groupBy({ it.merchantKey }, { it.description })
        if (categories.isEmpty() || printed.isEmpty()) return proposal
        val answers = ask(categories, printed).associateBy { it.key }.filterKeys(printed::containsKey)
        val named = SpendCategories(categories)
        return proposal.mapLines { line -> answers[line.merchantKey]?.let { placed(line, it, named) } ?: line }
    }

    private fun placed(
        line: StatementLine,
        answer: Answer,
        categories: SpendCategories
    ) = line.copy(
        merchant = answer.merchant?.trim()?.ifEmpty { null },
        category = categories.named(answer.category)
    )

    private fun ask(
        categories: List<SpendCategory>,
        printed: Map<String, List<String>>
    ): List<Answer> {
        val merchants = printed.map { (key, descriptions) -> mapOf("key" to key, "printed" to descriptions.distinct()) }
        val question = mapOf("categories" to categories, "merchants" to merchants)
        return model.suggest(INSTRUCTION, question, Reply()).merchants
    }

    private data class Reply(
        val merchants: List<Answer> = emptyList()
    )

    private data class Answer(
        val key: String = "",
        val merchant: String? = null,
        val category: String? = null
    )

    companion object {
        val INSTRUCTION =
            """
            You put card transactions in a person's spending categories. The JSON that follows lists their categories,
            each with a name and sometimes a description, and the merchants on their card statement, each with a key
            and the text the bank printed for it. Reply with JSON only, in this shape:
            {"merchants": [{"key": string, "merchant": string | null, "category": string | null}]}
            One entry for each merchant, with its key exactly as given.
            merchant is the business's usual name, for example "Netflix" for "NETFLIX.COM"; null when you do not know the business.
            Printed text often starts with a payment processor's prefix, such as "FP*" or "PAYPAL *": the merchant follows it.
            category is the name of one of the given categories, exactly as given, that spending at this business belongs in.
            Use null when you do not know what the business sells, or when no given category fits. Never name a category that is not given.
            """.trimIndent()
    }
}