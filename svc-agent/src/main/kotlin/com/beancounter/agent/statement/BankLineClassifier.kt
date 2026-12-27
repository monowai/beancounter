package com.beancounter.agent.statement

/**
 * Suggests what each bank line's money was for, and the caller's category for what was spent.
 * One question per statement, each payee asked about once in each direction, with only its
 * printed descriptions: no amounts, dates or balances. The user confirms what is suggested.
 *
 * A credit card payment is always a [BankLineKind.TRANSFER], whatever the model says and when it
 * says nothing: the card's own statement holds what was bought, so it would count twice as spending.
 * A bank transfer out that names one of the caller's categories, in the payer's label for the payee
 * or their reason, is in it, whatever the model says; else it is in the model's category, if any.
 * The model's kind is not used, as nothing printed shows one: with a category it is an expense,
 * and without one it stays [BankLineKind.UNCLASSIFIED].
 */
class BankLineClassifier(
    private val model: StatementModel
) {
    /**
     * [proposal] with each line's kind, payee and category, where the model knew them. A kind that
     * goes the other way, or none, leaves any line but a transfer out [BankLineKind.UNCLASSIFIED].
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
            when {
                isCardPayment(line) -> {
                    answered.copy(kind = BankLineKind.TRANSFER, category = null, paysCard = !line.credit)
                }
                transfersOut(line) -> {
                    transferred(answered, named)
                }
                else -> {
                    answered
                }
            }
        }
    }

    private fun transferred(
        line: BankLine,
        categories: SpendCategories
    ): BankLine {
        val category = categories.namedIn(BANK_WORDS.replace(line.description, " ")) ?: line.category
        val kind = if (category == null) BankLineKind.UNCLASSIFIED else BankLineKind.EXPENSE
        return line.copy(kind = kind, category = category)
    }

    private fun transfersOut(line: BankLine): Boolean = !line.credit && prints(line, BANK_TRANSFER)

    private fun isCardPayment(line: BankLine): Boolean =
        namesCreditCard(line) && prints(line, PAYMENT) && !prints(line, CHARGE)

    /** A bank also names its own cards by the plural alone: "Bill Payment, Example Cards". */
    private fun namesCreditCard(line: BankLine): Boolean =
        prints(line, CREDIT_CARD) || (prints(line, CARDS) && !prints(line, DEBIT_CARDS))

    /** The key drops what a bank prints between the words, and can drop one of them with a reference. */
    private fun prints(
        line: BankLine,
        words: Regex
    ): Boolean = listOf(line.description, line.merchantKey).any(words::containsMatchIn)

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
        return model
            .suggest(INSTRUCTION, mapOf("categories" to categories, "lines" to lines), Reply())
            .lines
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
        private val CREDIT_CARD = Regex("""\bCREDIT CARDS?\b""", RegexOption.IGNORE_CASE)
        private val CARDS = Regex("""\bCARDS\b""", RegexOption.IGNORE_CASE)

        /** With only spaces, or a reference in figures, between the words. */
        private val DEBIT_CARDS = Regex("""\bDEBIT\P{L}+CARDS?\b""", RegexOption.IGNORE_CASE)

        /** Named as a payment, or nothing but the card that was paid. */
        private val PAYMENT =
            Regex(
                """\b(?:(?:RE)?PAYMENT|PYMT|AUTOPAY|BILL)\b|^(?:GIRO )?CREDIT CARDS?$""",
                RegexOption.IGNORE_CASE
            )

        /** Named as a transfer, where a payment to a business over the same network (PayNow, FAST) is not. */
        private val BANK_TRANSFER =
            Regex("""\b(?:FUNDS?|FAST|BANK|INTERBANK) (?:TRANSFERS?|TRF|TFR)\b""", RegexOption.IGNORE_CASE)

        /** What the bank prints in a transfer around the payee and the payer's reason, its default reason too. */
        private val BANK_WORDS =
            Regex(
                """${BANK_TRANSFER.pattern}(?:\s*-\s*FAST\b)?|\bOTHR\b(?:\s+(?:FUNDS? )?(?:TRANSFER|PAYMENT)\s*$)?""",
                RegexOption.IGNORE_CASE
            )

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
            "EXPENSE": money out for goods, services, rent, bills, taxes or fees.
            "REFUND": money in that gives back an expense.
            "TRANSFER": money moved between the person's own accounts, a wallet top-up, a credit card repayment, or money to or from an investment or broker.
            "SALARY": pay from an employer.
            "INCOME": any other money in, such as interest or a dividend.
            "UNCLASSIFIED": the text does not say what it was for, such as a payment to or from a person with no reason given.
            In a transfer to a person, the words after "OTHR" are the payer's own reason for it, for example "OTHR Lunch today":
            use them for the kind and the category. "OTHR Transfer", or nothing after "OTHR", gives no reason.
            When you are not sure, use "UNCLASSIFIED". Do not guess.
            merchant is the business's usual name, for example "Netflix" for "NETFLIX.COM"; null when you do not know the business.
            category is the name of one of the given categories, exactly as given, for an "EXPENSE" or a "REFUND" only.
            Use null when you do not know, or when no given category fits. Never name a category that is not given.
            """.trimIndent()
    }
}