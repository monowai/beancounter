package com.beancounter.position.performance

import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.movesItsOwnAsset
import com.beancounter.common.model.signed
import com.beancounter.common.utils.convertedAt
import java.math.BigDecimal
import java.math.MathContext

// A trn's amounts in its portfolio's currency, converted through the rates stored on the trn.
// Null when a rate it needs was not stored.

/** The unsigned trade amount in portfolio currency; see [tradeToPortfolio]. */
internal fun Trn.tradeAmountIn(portfolio: Portfolio): BigDecimal? = tradeToPortfolio(tradeAmount.abs(), portfolio)

/** The trade amount in portfolio currency as it moves cash; see [signed]. */
internal fun Trn.signedAmountIn(portfolio: Portfolio): BigDecimal? = tradeAmountIn(portfolio)?.let(::signed)

/**
 * The trade's signed cash leg (cash currency) in portfolio currency, through the
 * trade's stored rates: cash -> trade via tradeCashRate, then trade -> portfolio
 * via tradePortfolioRate.
 */
internal fun Trn.cashLegIn(portfolio: Portfolio): BigDecimal? {
    val cash = signed(cashAmount)
    val cashCode = (cashCurrency ?: tradeCurrency).code
    return when {
        cash.signum() == 0 || cashCode == portfolio.currency.code -> cash
        cashCode == tradeCurrency.code -> tradeToPortfolio(cash, portfolio)
        tradeCashRate.signum() == 0 -> null
        else -> tradeToPortfolio(cash.divide(tradeCashRate, MathContext.DECIMAL128), portfolio)
    }
}

/**
 * An external cash flow's amount in portfolio currency, signed money in positive and
 * money out negative, converted with the trn's stored tradePortfolioRate.
 */
internal fun Trn.externalFlowIn(portfolio: Portfolio): BigDecimal? {
    // Without an account that pays, only the currency bought moves, and it comes in.
    if (trnType == TrnType.FX_BUY) return tradeToPortfolio(quantity.abs(), portfolio)
    // What moves its own asset does so by its quantity (see cashMoved), so the flow is that
    // quantity too. Taken from cashAmount, any difference between the two reads as return.
    val rawAmount =
        when {
            movesItsOwnAsset && quantity.signum() != 0 -> quantity
            cashAmount.signum() != 0 -> return cashLegIn(portfolio)
            else -> tradeAmount
        }
    return tradeToPortfolio(signed(rawAmount), portfolio)
}

/** [amount], in trade currency, converted to portfolio currency via the trn's stored tradePortfolioRate. */
private fun Trn.tradeToPortfolio(
    amount: BigDecimal,
    portfolio: Portfolio
): BigDecimal? = if (tradeCurrency.code == portfolio.currency.code) amount else amount convertedAt tradePortfolioRate