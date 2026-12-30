package com.beancounter.common.contracts

import com.beancounter.common.model.LeftOut
import java.math.BigDecimal

/**
 * Net Worth headline across a user's portfolios, in a single target
 * currency. Server-side owner of the derivation bc-view's useWealthSummary
 * used to do in the browser, so thin clients (mobile) never re-derive it.
 *
 * Reconciliation: [totalValue] = [holdingsValue] + [standaloneCompositeValue], of those that are known.
 * [healthcareReserve] is an informational subset (CPF MA style statutory
 * balances) and is NOT added — a held composite parent already carries it.
 *
 * A holding or account whose value is not known is in none of the totals and is named in [leftOut]. A total
 * is null when all that it would add up is left out.
 */
data class NetWorth(
    val asAt: String,
    val currency: String,
    val totalValue: BigDecimal? = BigDecimal.ZERO,
    /** Live aggregated positions total (PORTFOLIO view) in [currency]. */
    val holdingsValue: BigDecimal? = BigDecimal.ZERO,
    /** Non-reserve sub-account balances of composite configs with no parent position. */
    val standaloneCompositeValue: BigDecimal? = BigDecimal.ZERO,
    /** All MA sub-account balances across composite configs, in [currency]. */
    val healthcareReserve: BigDecimal? = BigDecimal.ZERO,
    val gainOnDay: BigDecimal? = BigDecimal.ZERO,
    /** [gainOnDay] against the previous day's [gainOnDayValue], in percentage points. */
    val gainOnDayPercent: BigDecimal? = BigDecimal.ZERO,
    /** [totalValue] without the balances stated again today, whose change [gainOnDay] does not count. */
    val gainOnDayValue: BigDecimal? = totalValue,
    /**
     * Money into the selected portfolios today from outside, in [currency]: a DEPOSIT, a purchase or cost
     * that names no account to pay it, units moved in at what they are worth, and the rise a stated cash
     * balance makes. Zero or more. Not part of [gainOnDay], which is what the holdings gained. Cash moved
     * between the selected portfolios to settle a trade is in neither, nor is a balance restated today that
     * [leftOut] names. Null when what moved is not known.
     */
    val flowsInOnDay: BigDecimal? = BigDecimal.ZERO,
    /**
     * Money out of the selected portfolios today in [currency], read as [flowsInOnDay] is: a WITHDRAWAL, a
     * DEDUCTION or EXPENSE taken from cash, and proceeds, a dividend or income that name no account to receive
     * them. Signed negative. Zero or less.
     */
    val flowsOutOnDay: BigDecimal? = BigDecimal.ZERO,
    /** [flowsInOnDay] + [flowsOutOnDay]: the day's net external cash flow. Null when either is. */
    val flowsOnDay: BigDecimal? = BigDecimal.ZERO,
    /**
     * Rolling 7-day move of the current holdings: each priced holding's value now against its
     * close 7 days before (the trading day on or before), at today's FX, as [gainOnDay] is.
     * Null when unknown: the week-ago prices could not be read, or none came back.
     */
    val weekChange: BigDecimal? = null,
    /**
     * [weekChange] in percentage points, against [totalValue] less [weekChange]: net worth with
     * the current holdings at their week-ago closes. Null when [weekChange] is.
     */
    val weekChangePercent: BigDecimal? = null,
    /** Rolling 30-day move of the current holdings, read as [weekChange] is. Null when unknown. */
    val monthChange: BigDecimal? = null,
    /** [monthChange] in percentage points, against [totalValue] less [monthChange]. Null when [monthChange] is. */
    val monthChangePercent: BigDecimal? = null,
    /**
     * 12-month move of the current holdings, read as [weekChange] is; from the first transaction
     * when that is less than 12 months old, see [yearChangeSinceInception]. Null when unknown.
     */
    val yearChange: BigDecimal? = null,
    /** [yearChange] in percentage points, against [totalValue] less [yearChange]. Null when [yearChange] is. */
    val yearChangePercent: BigDecimal? = null,
    /** True when [yearChange] runs from the first transaction in the selected portfolios, under 12 months ago. */
    val yearChangeSinceInception: Boolean = false,
    val portfolioCount: Int = 0,
    /** Liquidity-group breakdown of held positions, sorted by value descending. */
    val classificationBreakdown: List<NetWorthClassification> = emptyList(),
    /** Per-portfolio rows in resolution order; the client sorts. */
    val portfolios: List<NetWorthPortfolio> = emptyList(),
    /** What [totalValue], [holdingsValue], [standaloneCompositeValue] and the changes do not count. */
    val leftOut: List<LeftOut> = emptyList()
)

data class NetWorthClassification(
    val classification: String,
    val value: BigDecimal?,
    val percentage: BigDecimal?,
    val leftOut: List<LeftOut> = emptyList()
)

data class NetWorthPortfolio(
    val id: String,
    val code: String,
    val name: String,
    /** What is known of it, without what [leftOut] names. */
    val value: BigDecimal?,
    val percentage: BigDecimal?,
    /** Null when it has none: never valued, or no money went in. */
    val irr: BigDecimal?,
    /**
     * Change on day at the portfolio's last valuation, in the target currency. Null while something is left
     * out: that change is of the whole portfolio.
     */
    val gainOnDay: BigDecimal? = BigDecimal.ZERO,
    /** [gainOnDay] against the previous [gainOnDayValue], in percentage points. */
    val gainOnDayPercent: BigDecimal? = BigDecimal.ZERO,
    val leftOut: List<LeftOut> = emptyList(),
    /** What the part of it that [gainOnDay] counts is worth: without a balance stated again that day. */
    val gainOnDayValue: BigDecimal? = value
)

data class NetWorthResponse(
    override val data: NetWorth
) : Payload<NetWorth>