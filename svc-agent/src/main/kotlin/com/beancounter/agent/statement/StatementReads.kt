package com.beancounter.agent.statement

/** Reads a statement and suggests where its lines belong: the whole of one read, for either kind. */
class StatementReads(
    model: StatementModel
) {
    private val cardReader = StatementReader(model)
    private val cardClassifier = StatementClassifier(model)
    private val bankReader = BankStatementReader(model)
    private val bankClassifier = BankLineClassifier(model)

    fun card(
        document: StatementDocument,
        categories: List<SpendCategory>
    ): StatementProposal = cardClassifier.classify(cardReader.read(document), categories)

    fun bank(
        document: StatementDocument,
        categories: List<SpendCategory>
    ): BankStatementProposal = bankClassifier.classify(bankReader.read(document), categories)
}