package com.beancounter.position.irr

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
    }
}