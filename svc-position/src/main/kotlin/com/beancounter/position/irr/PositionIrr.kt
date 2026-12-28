package com.beancounter.position.irr

import com.beancounter.common.model.CashFlow
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.PeriodicCashFlows
import com.beancounter.common.model.Position
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The IRR a valuation reports, for one position or for a portfolio's combined cash flows.
 *
 * Simple ROI replaces XIRR for short periods, because XIRR annualises a short
 * holding into extreme figures. One threshold, [IrrCalculator.minHoldingDays]
 * (`beancounter.irr`), drives two checks that measure different spans:
 * - [ofPosition] measures the current holding, from the position's `opened` date to
 *   the valuation date. `opened` survives a sell-out and resets on re-entry, so a
 *   position re-bought last month reports ROI even when its first trade is years old.
 *   An ADD with a cost date opens on that date, so a holding recorded today at a cost
 *   paid years ago is annualised.
 * - [IrrCalculator.calculate] measures the cash flows, first to last. It is the only
 *   check a portfolio's combined flows get, and it still applies to a position that
 *   passed the first.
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
        val costBasis = moneyValues.costValue.toDouble()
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
     * IRR of the current holding of [position] as at [asAtDate], in [bucket]'s currency. While the holding is
     * younger than the threshold it is the simple return of the holding's own cash flows,
     * which a re-entry after a sell-out has reset; XIRR over those cash flows otherwise.
     * [roi] answers only when the holding has no cash flows.
     */
    fun ofPosition(
        position: Position,
        asAtDate: LocalDate,
        roi: BigDecimal,
        bucket: Position.In = Position.In.TRADE
    ): BigDecimal {
        val cashFlows = position.cashFlowsIn(bucket)
        if (cashFlows.cashFlows.isEmpty()) return roi
        val opened = position.dateValues.opened
        val holdingDays = if (opened == null) 0L else ChronoUnit.DAYS.between(opened, asAtDate)
        return if (holdingDays < irrCalculator.minHoldingDays) {
            BigDecimal.valueOf(irrCalculator.calculateSimpleRoi(cashFlows))
        } else {
            of(cashFlows)
        }
    }

    /**
     * IRR over every cycle [position] has been held, closed round trips included. Equals
     * the position IRR until the first re-entry after a sell-out. Call it after the
     * terminal market value is added to the current cycle.
     */
    fun lifetime(
        position: Position,
        asAtDate: LocalDate,
        roi: BigDecimal,
        bucket: Position.In = Position.In.TRADE
    ): BigDecimal =
        if (position.cashFlowsIn(bucket).closedCycles.isEmpty()) {
            ofPosition(position, asAtDate, roi, bucket)
        } else {
            of(position.cashFlowsIn(bucket).lifetime())
        }

    /**
     * IRR of [periodicCashFlows]. Zero is a real answer: a 0% return, or a series with no
     * IRR (no sign change, no cost basis), which [IrrCalculator.calculate] logs at debug.
     */
    fun of(periodicCashFlows: PeriodicCashFlows): BigDecimal =
        BigDecimal.valueOf(irrCalculator.calculate(periodicCashFlows))

    companion object {
        private const val COST_BASIS_SHORTFALL_TOLERANCE = 1e-9 // a share of the cost, past the reach of Double
    }
}