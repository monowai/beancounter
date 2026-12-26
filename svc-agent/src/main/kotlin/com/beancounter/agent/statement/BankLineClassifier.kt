package com.beancounter.agent.statement

/**
 * Suggests what each bank line's money was for, and the caller's category for what was spent.
 * One question per statement, each payee asked about once in each direction, with only its
 * printed descriptions: no amounts, dates or balances. The user confirms every line.
 */
class BankLineClassifier(
    private val model: StatementModel
) {
    /**
     * [proposal] with each line's kind, payee and category, where the model knew them. A kind that
     * goes the other way, or none, leaves the line as [BankLineKind.unsure] has it.
     */
    fun classify(
        proposal: BankStatementProposal,
        categories: List<SpendCategory>
    ): BankStatementProposal {
        val printed =
            proposal.accounts
                .flatMap { it.lines }
                .filter { it.merchantKey.isNotBlank() }
                .groupBy({ Payee(it.merchantKey, it.credit) }, { it.description })
        if (printed.isEmpty()) return proposal
        val answers = ask(categories, printed).associateBy { Payee(it.key, it.direction == IN) }
        val byName = categories.associateBy { it.name.lowercase() }
        return proposal.mapLines { line ->
            answers[Payee(line.merchantKey, line.credit)]?.let { placed(line, it, byName) } ?: line
        }
    }

    private fun placed(
        line: BankLine,
        answer: Answer,
        byName: Map<String, SpendCategory>
    ): BankLine {
        val kind = BankLineKind.of(answer.kind)?.takeIf { it.fits(line.credit) } ?: line.kind
        return line.copy(
            merchant = answer.merchant?.trim()?.ifEmpty { null },
            kind = kind,
            category = answer.category?.takeIf { kind.spending }?.let { byName[it.trim().lowercase()]?.name }
        )
    }

    private fun ask(
        categories: List<SpendCategory>,
        printed: Map<Payee, List<String>>
    ): List<Answer> {
        val lines =
            printed.map { (payee, descriptions) ->
                mapOf(
                    "key" to payee.key,
                    "direction" to if (payee.credit) IN else OUT,
                    "printed" to descriptions.distinct()
                )
            }
        return model.suggest(INSTRUCTION, mapOf("categories" to categories, "lines" to lines), Reply::class.java)?.lines
            ?: emptyList()
    }

    private data class Payee(
        val key: String,
        val credit: Boolean
    )

    private data class Reply(
        val lines: List<Answer> = emptyList()
    )

    private data class Answer(
        val key: String = "",
        val direction: String? = null,
        val merchant: String? = null,
        val kind: String? = null,
        val category: String? = null
    )

    companion object {
        private const val IN = "in"
        private const val OUT = "out"

        val INSTRUCTION =
            """
            You say what the money on a person's bank account statement was for. The JSON that follows lists their spending
            categories, each with a name and sometimes a description, and the lines on the statement, each with a key,
            a direction ("in" is money into the account, "out" is money out of it) and the text the bank printed for it.
            Reply with JSON only, in this shape:
            {"lines": [{"key": string, "direction": "in" | "out", "kind": string, "merchant": string | null, "category": string | null}]}
            One entry for each line, with its key and direction exactly as given.
            kind is one of:
            "EXPENSE": money out for goods, services, rent, bills, taxes, fees or a payment to another person.
            "REFUND": money in that gives back an expense.
            "TRANSFER": money moved between the person's own accounts, a wallet top-up, a credit card repayment, or money to or from an investment or broker.
            "SALARY": pay from an employer.
            "INCOME": any other money in, such as interest, a dividend or a payment from another person.
            When you are not sure, use "EXPENSE" for money out and "INCOME" for money in.
            merchant is the business's usual name, for example "Netflix" for "NETFLIX.COM"; null when you do not know the business.
            category is the name of one of the given categories, exactly as given, for an "EXPENSE" or a "REFUND" only.
            Use null when you do not know, or when no given category fits. Never name a category that is not given.
            """.trimIndent()
    }
}