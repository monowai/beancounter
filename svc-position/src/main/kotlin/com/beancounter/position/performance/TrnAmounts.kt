package com.beancounter.position.performance

import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.movesItsOwnAsset
import com.beancounter.common.model.signed
import com.beancounter.common.utils.CashUtils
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
    if (isCashUnknown) return null
    val cash = signed(cashAmount)
    val cashCode = (cashCurrency ?: tradeCurrency).code
    return when {
        cash.signum() == 0 || cashCode == portfolio.currency.code -> cash
        cashCode == tradeCurrency.code -> tradeToPortfolio(cash, portfolio)
        tradeCashRate.signum() == 0 -> null
        else -> tradeToPortfolio(cash.divide(tradeCashRate, MathContext.DECIMAL128), portfolio)
    }
}

/** Whether it settled in another currency at a rate that is not known: its cash amount is then stored as zero. */
private val Trn.isCashUnknown: Boolean
    get() =
        TrnType.isCashImpacted(trnType) && cashAsset != null && cashAmount.signum() == 0 &&
            tradeAmount.signum() != 0 && tradeCashRate.signum() == 0 &&
            (cashCurrency ?: tradeCurrency).code != tradeCurrency.code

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

/**
 * Whether this is a trade, dividend, income or cost of a holding that names no account: what paid for it,
 * or received it, is then outside the portfolio.
 */
internal val Trn.isSettledOutside: Boolean
    get() =
        cashAsset == null &&
            TrnType.isCashImpacted(trnType) &&
            trnType !in cashTypes &&
            !cashUtils.isCashOrOnCashMarket(asset)

/** Whether an account that pays for the currency bought was not named: it was paid for from outside. */
internal val Trn.isCurrencyFromOutside: Boolean
    get() = trnType == TrnType.FX_BUY && cashAsset == null

/**
 * What this trn brings into the portfolio from outside, or takes out, in the portfolio's currency: the
 * other side of what no account settled, and otherwise the cash it moves. Null without a rate it needs.
 */
internal fun Trn.moneyMovedIn(portfolio: Portfolio): BigDecimal? =
    if (isSettledOutside) signedAmountIn(portfolio)?.negate() else externalFlowIn(portfolio)

/** Whether [moneyMovedIn] is money in, unless this trn takes back an earlier one. */
internal val Trn.isMoneyIn: Boolean
    get() = isCurrencyFromOutside || TrnType.isCashCredited(trnType) != isSettledOutside

private val cashTypes = setOf(TrnType.DEPOSIT, TrnType.WITHDRAWAL, TrnType.FX_BUY)
private val cashUtils = CashUtils()

/** [amount], in trade currency, converted to portfolio currency via the trn's stored tradePortfolioRate. */
private fun Trn.tradeToPortfolio(
    amount: BigDecimal,
    portfolio: Portfolio
): BigDecimal? = if (tradeCurrency.code == portfolio.currency.code) amount else amount convertedAt tradePortfolioRate