package com.beancounter.agent.statement

/**
 * Suggests what each bank line's money was for, and the caller's category for what was spent.
 * One question per statement, each payee asked about once in each direction, with only its
 * printed descriptions: no amounts, dates or balances. The user confirms every line.
 *
 * A credit card payment is always a [BankLineKind.TRANSFER], whatever the model says and when it
 * says nothing: the card's own statement holds what was bought, so it would count twice as spending.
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
        val answers = if (printed.isEmpty()) emptyMap() else ask(categories, printed)
        val named = SpendCategories(categories)
        return proposal.mapLines { line ->
            val answered = answers[Payee(line.merchantKey, line.credit)]?.let { placed(line, it, named) } ?: line
            if (paysCard(line)) answered.copy(kind = BankLineKind.TRANSFER, category = null) else answered
        }
    }

    private fun paysCard(line: BankLine): Boolean =
        CREDIT_CARD.containsMatchIn(line.description) &&
            PAYMENT.containsMatchIn(line.description) &&
            !CHARGE.containsMatchIn(line.description)

    private fun placed(
        line: BankLine,
        answer: Answer,
        categories: SpendCategories
    ): BankLine {
        val kind = BankLineKind.of(answer.kind)?.takeIf { it.fits(line.credit) } ?: line.kind
        return line.copy(
            merchant = answer.merchant?.trim()?.ifEmpty { null },
            kind = kind,
            category = categories.named(answer.category).takeIf { kind.spending }
        )
    }

    /** The model's answer about each payee, asked by its place in the question, so that a reply stays short. */
    private fun ask(
        categories: List<SpendCategory>,
        printed: Map<Payee, List<String>>
    ): Map<Payee, Answer> {
        val payees = printed.keys.toList()
        val lines =
            payees.mapIndexed { id, payee ->
                mapOf(
                    "id" to id,
                    "direction" to if (payee.credit) "in" else "out",
                    "printed" to printed.getValue(payee).distinct()
                )
            }
        val reply = model.suggest(INSTRUCTION, mapOf("categories" to categories, "lines" to lines), Reply::class.java)
        return reply
            ?.lines
            .orEmpty()
            .mapNotNull { answer -> payees.getOrNull(answer.id)?.let { it to answer } }
            .toMap()
    }

    private data class Payee(
        val key: String,
        val credit: Boolean
    )

    private data class Reply(
        val lines: List<Answer> = emptyList()
    )

    private data class Answer(
        val id: Int = -1,
        val merchant: String? = null,
        val kind: String? = null,
        val category: String? = null
    )

    companion object {
        /** A bank also names its own cards by the plural alone: "Bill Payment, Example Cards". */
        private val CREDIT_CARD = Regex("""\bCREDIT CARDS?\b|(?<!DEBIT )\bCARDS\b""", RegexOption.IGNORE_CASE)
        private val PAYMENT = Regex("""\b(?:(?:RE)?PAYMENT|PYMT|AUTOPAY|BILL)\b""", RegexOption.IGNORE_CASE)

        /** What the bank itself charges for a card, which is spending. */
        private val CHARGE = Regex("""\b(?:FEES?|INTEREST|CHARGES?)\b""", RegexOption.IGNORE_CASE)

        val INSTRUCTION =
            """
            You say what the money on a person's bank account statement was for. The JSON that follows lists their spending
            categories, each with a name and sometimes a description, and the lines on the statement, each with an id,
            a direction ("in" is money into the account, "out" is money out of it) and the text the bank printed for it.
            Reply with JSON only, in this shape:
            {"lines": [{"id": number, "kind": string, "merchant": string | null, "category": string | null}]}
            One entry for each line, with its id exactly as given.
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