package com.beancounter.agent.statement

/**
 * How one [kind] of statement is read: its document is made as the kind needs, then read and its
 * lines given a suggested place among the user's categories.
 */
class StatementRead<T : Any>(
    val kind: StatementKind,
    val read: (StatementDocument, List<SpendCategory>) -> T
)

/** The read of each kind of statement. */
class StatementReads(
    model: StatementModel
) {
    private val cardReader = StatementReader(model)
    private val csvReader = UnbilledCsvReader(model)
    private val cardClassifier = StatementClassifier(model)
    private val bankReader = BankStatementReader(model)
    private val bankClassifier = BankLineClassifier(model)

    val card =
        StatementRead(StatementKind.CARD) { document, categories ->
            cardClassifier.classify(document.csv?.let(csvReader::read) ?: cardReader.read(document), categories)
        }

    val bank =
        StatementRead(StatementKind.BANK) { document, categories ->
            bankClassifier.classify(bankReader.read(document), categories)
        }
}