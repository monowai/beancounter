package com.beancounter.position.irr

import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Position
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.MathContext

/**
 * The IRR a valuation reports, for one position or for a portfolio's combined cash flows.
 * [IrrCalculator] says when it is a yearly rate and when the return of the period held.
 */
@Component
class PositionIrr(
    private val irrCalculator: IrrCalculator
) {
    /**
     * Anchor the IRR investment to the position's cost basis.
     *
     * A `BALANCE` snapshot (CPF, pensions) records its opening principal as a
     * cost-basis entry, NOT a cash transaction — so it is absent from the IRR
     * cash flows, while the terminal market value (added next) DOES include it.
     * That asymmetry makes the opening principal look like pure return (e.g. a
     * property-less CPF balance reporting a 3805% IRR). Cost basis is tracked
     * correctly (snapshot-aware) by BalanceBehaviour, so when the recorded
     * investment (sum of negative cash flows) falls short of it, prepend the
     * shortfall as an opening investment cash flow at the holding's open date.
     * For ordinary traded positions the cash flows already equal cost basis, so
     * the shortfall is ~0 and this is a no-op.
     *
     * [moneyValues] and the cash flows are both [bucket]'s, so in one currency.
     */
    fun anchorOpeningCostBasis(
        position: Position,
        moneyValues: MoneyValues,
        bucket: Position.In = Position.In.TRADE
    ) {
        val cashFlows = position.cashFlowsIn(bucket).cashFlows
        val costBasis = moneyValues.costValue?.toDouble() ?: 0.0
        if (costBasis <= 0.0) return
        val recordedInvestment =
            cashFlows
                .filter { it.amount < 0.0 }
                .sumOf { -it.amount }
        val shortfall = costBasis - recordedInvestment
        if (shortfall > costBasis * COST_BASIS_SHORTFALL_TOLERANCE) {
            cashFlows.add(
                0,
                CashFlow(
                    -shortfall,
                    position.dateValues.opened ?: position.dateValues.firstTransaction ?: return
                )
            )
        }
    }

    /**
     * IRR of the current holding of [position], in [bucket]'s currency. Call it after the terminal
     * market value is added. A re-entry after a sell-out has reset the cash flows, so a holding
     * re-bought last month reports the month's return however old its first trade is; an ADD with a
     * cost date starts on that date.
     */
    fun ofPosition(
        position: Position,
        bucket: Position.In = Position.In.TRADE
    ): BigDecimal? = of(position.cashFlowsIn(bucket))

    /**
     * IRR over every cycle [position] has been held, closed round trips included. Equals
     * the position IRR until the first re-entry after a sell-out.
     */
    fun lifetime(
        position: Position,
        bucket: Position.In = Position.In.TRADE
    ): BigDecimal? = of(position.cashFlowsIn(bucket).lifetime())

    /**
     * IRR of [periodicCashFlows], or null when they have none or one of them is not known. Zero is a
     * real answer: a 0% return.
     */
    fun of(periodicCashFlows: PeriodicCashFlows): BigDecimal? =
        periodicCashFlows
            .takeIf { it.isKnown }
            ?.let(irrCalculator::calculate)
            ?.let { BigDecimal(it, SIGNIFICANT).stripTrailingZeros() }

    companion object {
        // As many digits as the solver gets right: the rest is binary floating-point noise.
        private val SIGNIFICANT = MathContext(14)
        private const val COST_BASIS_SHORTFALL_TOLERANCE = 1e-9 // a share of the cost, past the reach of Double
    }
}