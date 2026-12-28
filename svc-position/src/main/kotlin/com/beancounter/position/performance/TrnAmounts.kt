package com.beancounter.position.performance

import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.signed
import com.beancounter.common.utils.MathUtils
import java.math.BigDecimal
import java.math.MathContext

// A trn's amounts in its portfolio's currency, converted through the rates stored on the trn.

/** The unsigned trade amount in portfolio currency; see [tradeToPortfolio]. */
internal fun Trn.tradeAmountIn(portfolio: Portfolio): BigDecimal = tradeToPortfolio(tradeAmount.abs(), portfolio)

/** The trade amount in portfolio currency as it moves cash; see [signed]. */
internal fun Trn.signedAmountIn(portfolio: Portfolio): BigDecimal = signed(tradeAmountIn(portfolio))

/**
 * The trade's signed cash leg (cash currency) in portfolio currency, through the
 * trade's stored rates: cash -> trade via tradeCashRate, then trade -> portfolio
 * via tradePortfolioRate.
 */
internal fun Trn.cashLegIn(portfolio: Portfolio): BigDecimal {
    val cash = signed(cashAmount)
    val cashCode = (cashCurrency ?: tradeCurrency).code
    if (cashCode == portfolio.currency.code) return cash
    val inTrade =
        if (cashCode == tradeCurrency.code || tradeCashRate.signum() == 0) {
            cash
        } else {
            cash.divide(tradeCashRate, MathContext.DECIMAL128)
        }
    return tradeToPortfolio(inTrade, portfolio)
}

/**
 * An external cash flow's amount in portfolio currency, signed money in positive and
 * money out negative, converted with the trn's stored tradePortfolioRate.
 */
internal fun Trn.externalFlowIn(portfolio: Portfolio): BigDecimal {
    // A DEPOSIT, WITHDRAWAL or DEDUCTION moves the cash balance by its quantity
    // (see DepositBehaviour), so the flow is that quantity too. Taking it from
    // cashAmount let the two drift apart, and the difference read as return.
    val rawAmount =
        when {
            TrnType.isCash(trnType) && quantity.signum() != 0 -> quantity
            cashAmount.signum() != 0 -> return cashLegIn(portfolio)
            else -> tradeAmount
        }
    return tradeToPortfolio(signed(rawAmount), portfolio)
}

/**
 * [amount], in trade currency, converted to portfolio currency via the trn's stored
 * tradePortfolioRate. Unconverted when the currencies match or
 * no rate is stored (a zero rate).
 */
private fun Trn.tradeToPortfolio(
    amount: BigDecimal,
    portfolio: Portfolio
): BigDecimal =
    if (tradeCurrency.code == portfolio.currency.code) amount else MathUtils.convert(amount, tradePortfolioRate)