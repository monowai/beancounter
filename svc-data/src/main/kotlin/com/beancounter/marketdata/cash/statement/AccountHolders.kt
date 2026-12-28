package com.beancounter.marketdata.cash.statement

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.cash.ladder.AccountLedger
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Component

/** Which of an owner's portfolios hold money in a cash account. */
@Component
class AccountHolders(
    private val trnRepository: TrnRepository,
    private val dateUtils: DateUtils
) {
    /**
     * A balance is of one portfolio, and the statement's of the whole account.
     * @throws BusinessException when another of the owner's portfolios holds money in the account
     */
    fun requireOnly(
        portfolio: Portfolio,
        cashAssetId: String
    ) {
        val others = trnRepository.findOtherPortfolioIdsWithCash(portfolio.owner.id, cashAssetId, portfolio.id)
        val holds =
            others.any {
                val settled =
                    trnRepository.findByPortfolioIdAndCashAssetId(
                        it,
                        cashAssetId,
                        dateUtils.date,
                        TrnStatus.SETTLED
                    )
                AccountLedger(cashAssetId, settled.toList()).balance.signum() != 0
            }
        if (holds) throw BusinessException("Another of your portfolios holds money in this account: move it here first")
    }
}