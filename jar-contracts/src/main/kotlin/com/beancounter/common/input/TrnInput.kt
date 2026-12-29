package com.beancounter.common.input

import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.CpfSource
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Incoming request to mutate a transaction
 */
data class TrnInput(
    val callerRef: CallerRef = CallerRef(),
    val assetId: String? = null,
    // Optional, specific cash balance
    val cashAssetId: String? = null,
    val trnType: TrnType = TrnType.BUY,
    val quantity: BigDecimal = BigDecimal.ZERO,
    val tradeCurrency: String = "",
    val cashCurrency: String? = null,
    // Trade to Portfolio Base Rate. Calculated if zero
    var tradeBaseRate: BigDecimal = BigDecimal.ZERO,
    // Trade to Cash Settlement Rate. Calculated if zero
    // cashAmount/tradeAmount
    var tradeCashRate: BigDecimal = BigDecimal.ZERO,
    // Trade CCY to portfolio Currency. Calculated if zero
    var tradePortfolioRate: BigDecimal = BigDecimal.ZERO,
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd"
    )
    val tradeDate: LocalDate = DateUtils().date,
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd"
    )
    var settleDate: LocalDate? = null,
    /**
     * When the cost was paid, for performance only; quantity, splits and dividends follow
     * tradeDate. Null means tradeDate.
     */
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd"
    )
    val costDate: LocalDate? = null,
    // In trade Currency
    val fees: BigDecimal = BigDecimal.ZERO,
    val price: BigDecimal = BigDecimal.ZERO,
    val tradeAmount: BigDecimal = BigDecimal.ZERO,
    val tax: BigDecimal = BigDecimal.ZERO,
    // End In trade Currency
    val status: TrnStatus = TrnStatus.PROPOSED,
    var comments: String? = null,
    val cashAmount: BigDecimal = BigDecimal.ZERO,
    val brokerId: String? = null,
    val modelId: String? = null,
    val subAccounts: Map<String, BigDecimal>? = null,
    // A payslip's CPF legs only. See Trn.cpfSource.
    val cpfSource: CpfSource? = null,
    // The portfolio whose cash this moves. On an edit, null keeps the one it has. See Trn.cashPortfolioId.
    val cashPortfolioId: String? = null
)