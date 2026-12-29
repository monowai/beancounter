package com.beancounter.position.performance

import com.beancounter.common.model.Currency
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.movesItsOwnAsset
import com.beancounter.common.model.signed
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.convertedAt
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate

// A trn's amounts in its portfolio's currency, converted through the rates stored on the trn.
// Null when a rate it needs was not stored.

/** The unsigned trade amount in portfolio currency; see [tradeToPortfolio]. */
internal fun Trn.tradeAmountIn(portfolio: Portfolio): BigDecimal? = tradeToPortfolio(tradeAmount.abs(), portfolio)

/** The trade amount in portfolio currency as it moves cash; see [signed]. */
internal fun Trn.signedAmountIn(portfolio: Portfolio): BigDecimal? = tradeAmountIn(portfolio)?.let(::signed)

/** The market's rate from one currency into another on a day; null when the day has none. */
fun interface DayRates {
    fun of(
        day: LocalDate,
        from: Currency,
        into: Currency
    ): BigDecimal?

    companion object {
        /** Asks the market for nothing: every amount is taken at the rate its trn states. */
        val STATED = DayRates { _, _, _ -> null }
    }
}

/** Money in the currency it moved in; [amount] is null when it is not known. */
internal class Moved(
    val amount: BigDecimal?,
    val currency: Currency
)

/**
 * [moved] by this trn, in [portfolio]'s currency: as it is when it is in that already, else at the rate of the
 * day, and on a day without one at the rate this trn states. Null without either.
 */
internal fun Trn.convert(
    moved: Moved,
    portfolio: Portfolio,
    rates: DayRates = DayRates.STATED
): BigDecimal? {
    val amount = moved.amount
    if (amount == null || amount.signum() == 0 || moved.currency.code == portfolio.currency.code) return amount
    return amount convertedAt rates.of(tradeDate, moved.currency, portfolio.currency) ?: atStatedRate(moved, portfolio)
}

/** What an account paid in another currency goes through both rates: its own to the trade's, and that one's. */
private fun Trn.atStatedRate(
    moved: Moved,
    portfolio: Portfolio
): BigDecimal? =
    when {
        moved.currency.code == tradeCurrency.code -> {
            moved.amount?.let { tradeToPortfolio(it, portfolio) }
        }
        tradeCashRate.signum() == 0 -> {
            null
        }
        else -> {
            moved.amount?.divide(tradeCashRate, MathContext.DECIMAL128)?.let { tradeToPortfolio(it, portfolio) }
        }
    }

/** What the trade moves in the account that settles it. */
internal val Trn.cashLeg: Moved
    get() = Moved(if (isCashUnknown) null else signed(cashAmount), cashCurrency ?: tradeCurrency)

/** Whether it settled in another currency at a rate that is not known: its cash amount is then stored as zero. */
private val Trn.isCashUnknown: Boolean
    get() =
        TrnType.isCashImpacted(trnType) && cashAsset != null && cashAmount.signum() == 0 &&
            tradeAmount.signum() != 0 && tradeCashRate.signum() == 0 &&
            (cashCurrency ?: tradeCurrency).code != tradeCurrency.code

/** An external cash flow, money in positive and money out negative. */
private val Trn.externalFlow: Moved
    get() =
        when {
            // Without an account that pays, only the currency bought moves, and it comes in.
            trnType == TrnType.FX_BUY -> Moved(quantity.abs(), tradeCurrency)
            // What moves its own asset does so by its quantity (see cashMoved), so the flow is that
            // quantity too. Taken from cashAmount, any difference between the two reads as return.
            movesItsOwnAsset && quantity.signum() != 0 -> Moved(signed(quantity), tradeCurrency)
            cashAmount.signum() != 0 -> cashLeg
            else -> Moved(signed(tradeAmount), tradeCurrency)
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
 * What this trn brings into the portfolio from outside, or takes out: the other side of what no account
 * settled, in the currency it was paid in, and otherwise the cash it moves.
 */
internal val Trn.moneyMoved: Moved
    get() {
        if (!isSettledOutside) return externalFlow
        val isPaidInAnother = cashAmount.signum() != 0 && cashLeg.currency.code != tradeCurrency.code
        val paid = if (isPaidInAnother) cashLeg else Moved(signed(tradeAmount), tradeCurrency)
        return Moved(paid.amount?.negate(), paid.currency)
    }

/** Whether [moneyMoved] is money in, unless this trn takes back an earlier one. */
internal val Trn.isMoneyIn: Boolean
    get() = isCurrencyFromOutside || TrnType.isCashCredited(trnType) != isSettledOutside

private val cashTypes = setOf(TrnType.DEPOSIT, TrnType.WITHDRAWAL, TrnType.FX_BUY)
private val cashUtils = CashUtils()

/** [amount], in trade currency, converted to portfolio currency via the trn's stored tradePortfolioRate. */
private fun Trn.tradeToPortfolio(
    amount: BigDecimal,
    portfolio: Portfolio
): BigDecimal? = if (tradeCurrency.code == portfolio.currency.code) amount else amount convertedAt tradePortfolioRate