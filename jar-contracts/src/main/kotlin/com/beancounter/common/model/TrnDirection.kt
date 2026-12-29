package com.beancounter.common.model

import com.beancounter.common.utils.CashUtils
import java.math.BigDecimal
import java.math.MathContext

/**
 * Whether this trn takes back an earlier one of its type: an income, dividend, expense or deduction
 * with a negative trade amount. Only the trade amount tells, as sources sign the cash amount and the
 * quantity either way. Every other type has one direction, whichever sign it was recorded with.
 */
val Trn.isReversal: Boolean
    get() = trnType.reverses(tradeAmount)

/** Whether [tradeAmount], as recorded, takes back an earlier entry of this type. */
fun TrnType.reverses(tradeAmount: BigDecimal): Boolean = this in reversible && tradeAmount.signum() < 0

private val reversible = setOf(TrnType.DIVI, TrnType.INCOME, TrnType.EXPENSE, TrnType.DEDUCTION)

/**
 * [amount] of this trn as it moves cash: in for a credit, out for a debit, and the other way for a
 * reversal. Zero for a type that moves no cash. The sign of [amount] is not read, as a stored amount
 * may carry either.
 */
fun Trn.signed(amount: BigDecimal): BigDecimal = trnType.signed(amount, isReversal)

/** See [Trn.signed]. */
fun TrnType.signed(
    amount: BigDecimal,
    isReversal: Boolean
): BigDecimal = amount.abs().multiply(BigDecimal(if (isReversal) -cashSign else cashSign))

/**
 * What this trn adds to the cash it moves, in that cash's currency. A deposit or withdrawal, and a
 * deduction made on cash, move the asset they are recorded on by their quantity. Anything else,
 * a deduction on a holding included, moves the account it settles in by its cash amount.
 */
val Trn.cashMoved: BigDecimal
    get() = signed(if (movesItsOwnAsset) quantity else cashAmount)

/** The balance a BALANCE states: its trade amount, or its quantity when none was recorded. */
val Trn.statedBalance: BigDecimal
    get() = if (tradeAmount.signum() == 0) quantity else tradeAmount

/** See [cashMoved]. */
val Trn.movesItsOwnAsset: Boolean
    get() =
        when (trnType) {
            TrnType.DEPOSIT, TrnType.WITHDRAWAL -> true
            TrnType.DEDUCTION -> cashUtils.isCashOrOnCashMarket(asset)
            else -> false
        }

private val cashUtils = CashUtils()

/** Whether this trn takes cash out of its account. */
val Trn.takesCash: Boolean
    get() = signed(BigDecimal.ONE).signum() < 0

/**
 * What this trn returned from the holding to its investor, in trade currency: negative when it
 * paid money in. It is the trade amount, which cost and gains use too, in the direction of its type.
 * Null when no trade amount was recorded and there is no rate to take the cash amount instead, or
 * when what moved in was not said to have cost anything.
 */
val Trn.returned: BigDecimal?
    get() =
        when (trnType) {
            TrnType.SPLIT, TrnType.BALANCE, TrnType.IGNORE -> BigDecimal.ZERO
            // Takes the sign it was recorded with: a cost can be raised or lowered.
            TrnType.COST_ADJUST -> if (tradeAmount.signum() == 0) cashInTradeCurrency else tradeAmount.negate()
            TrnType.REDUCE -> moved
            TrnType.ADD -> if (isAddedAtUnknownCost) null else moved?.negate()
            // Money put into the holding itself, so what is a credit to it is paid in by its investor.
            TrnType.DEPOSIT, TrnType.WITHDRAWAL -> moved?.let(::signed)?.negate()
            else -> moved?.let(::signed)
        }

/**
 * Units moved in with no amount recorded. A price of zero is what a trn holds when none was given, so
 * nothing here says that they were free.
 */
val Trn.isAddedAtUnknownCost: Boolean
    get() =
        trnType == TrnType.ADD && quantity.signum() != 0 && tradeAmount.signum() == 0 && cashAmount.signum() == 0

/** The money moved, unsigned. */
private val Trn.moved: BigDecimal?
    get() = (if (tradeAmount.signum() == 0) cashInTradeCurrency else tradeAmount)?.abs()

/**
 * The signed cash amount, which is in the currency the trade settled in, taken to trade currency.
 * It stands in for a trade amount that was never recorded. Null when there is no rate to take it.
 */
private val Trn.cashInTradeCurrency: BigDecimal?
    get() =
        when {
            cashAmount.signum() == 0 || (cashCurrency ?: tradeCurrency).code == tradeCurrency.code -> cashAmount
            tradeCashRate.signum() != 0 -> cashAmount.divide(tradeCashRate, MathContext.DECIMAL64)
            else -> null
        }