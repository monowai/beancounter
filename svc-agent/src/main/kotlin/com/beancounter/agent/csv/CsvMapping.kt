package com.beancounter.agent.csv

import com.beancounter.common.model.TrnType

/**
 * How a user's transaction CSV maps onto Beancounter's columns, in the shape bc-view's
 * `CsvMapping` reads.
 *
 * @property columns one entry per header, in order: a [MAPPABLE_COLUMNS] name, or null
 *   for a header that fits none
 * @property typeValues a value as written in the file's type column to its [TRN_TYPES] type
 * @property dateFormat one of [DATE_FORMATS]
 * @property market the exchange code the file implies for every row, or empty
 */
data class CsvMapping(
    val columns: List<String?>,
    val typeValues: Map<String, String>,
    val dateFormat: String,
    val market: String
)

/** The header row and a few sample rows of a user's CSV, as the caller sends them. */
data class CsvMappingRequest(
    val headers: List<String?>,
    val samples: List<List<String?>>
)

/** The suggested mapping, wrapped as bc-view's proxy answers it. */
data class CsvMappingResponse(
    val data: CsvMapping
)

/** The columns a user's own file can supply; the import fills in the rest. */
val MAPPABLE_COLUMNS =
    listOf(
        "CallerId",
        "Batch",
        "Date",
        "Type",
        "Code",
        "Market",
        "Name",
        "Quantity",
        "Price",
        "Fees",
        "TradeAmount",
        "CashAmount",
        "TradeCurrency",
        "CashCurrency",
        "Comments"
    )

/** The transaction types a mapped type value may name. */
val TRN_TYPES =
    listOf(
        TrnType.BUY,
        TrnType.SELL,
        TrnType.ADD,
        TrnType.REDUCE,
        TrnType.DIVI,
        TrnType.SPLIT,
        TrnType.DEPOSIT,
        TrnType.WITHDRAWAL,
        TrnType.INCOME,
        TrnType.EXPENSE,
        TrnType.DEDUCTION,
        TrnType.FX_BUY,
        TrnType.BALANCE,
        TrnType.COST_ADJUST
    ).map { it.name }

val DATE_FORMATS = listOf("YYYY-MM-DD", "DD/MM/YYYY", "MM/DD/YYYY")