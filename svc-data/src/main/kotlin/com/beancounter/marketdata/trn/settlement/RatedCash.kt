package com.beancounter.marketdata.trn.settlement

import com.beancounter.common.model.Trn
import com.beancounter.common.model.isCashAmountMissing
import com.beancounter.marketdata.trn.CashTrnServices

/**
 * Works out the cash amount of a trade that was recorded before it had a rate, which stored it as zero.
 * Returns whether there was one to work out.
 */
internal fun Trn.deriveCashAmount(): Boolean {
    val isMissing = isCashAmountMissing
    if (isMissing) cashAmount = CashTrnServices.cashImpact(trnType, tradeAmount, tradeCashRate)
    return isMissing
}