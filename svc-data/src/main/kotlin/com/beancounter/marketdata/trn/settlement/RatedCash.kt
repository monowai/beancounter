package com.beancounter.marketdata.trn.settlement

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.trn.CashTrnServices

/**
 * Works out the cash amount of a trade that was recorded before it had a rate, which stored it as zero.
 * Returns whether there was one to work out.
 */
internal fun Trn.deriveCashAmount(): Boolean {
    val isMissing =
        TrnType.isCashImpacted(trnType) && cashAsset != null && cashAmount.signum() == 0 && tradeAmount.signum() != 0
    if (isMissing) cashAmount = CashTrnServices.cashImpact(trnType, tradeAmount, tradeCashRate)
    return isMissing
}