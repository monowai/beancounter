package com.beancounter.position.accumulation

import com.beancounter.common.model.DayDeal
import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.rateFor
import com.beancounter.common.model.statedBalance
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.minusKnown
import com.beancounter.common.utils.plusKnown
import com.beancounter.position.marketvalue.AverageCost
import com.beancounter.position.marketvalue.CashCost
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Sets a position to the balance a trn states. No cash moves with it.
 *
 * On cash all of the change was paid in or out. On any other account held as a balance, such as a pension,
 * part of it can be gain, so its cost follows what is known of the money that moved; see [paidInWith].
 */
@Service
class BalanceBehaviour(
    val currencyResolver: CurrencyResolver,
    private val cashUtils: CashUtils = CashUtils()
) : AccumulationStrategy {
    private val cashCost = CashCost()
    private val averageCost = AverageCost()
    override val supportedType: TrnType
        get() = TrnType.BALANCE

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        val held = position.quantityValues.getTotal()
        val moved = trn.statedBalance.subtract(held)
        // Composite policies (CPF / ILP / generic pension) carry a per-bucket
        // map on the BALANCE trn. Snapshot semantics: overwrite (not add) so
        // re-running with a fresh balance replaces the previous snapshot,
        // mirroring the absolute quantity.
        val subAccounts = trn.subAccounts
        if (!subAccounts.isNullOrEmpty()) {
            position.subAccounts.clear()
            position.subAccounts.putAll(subAccounts)
        }
        if (cashUtils.isCash(position.asset)) {
            position.quantityValues.resetTo(trn.statedBalance)
            Position.In.entries.forEach {
                cashCost.value(valuesIn(it, trn, position), position, moved, trn.rateFor(it))
            }
        } else {
            // The same balance stated again says nothing new of what was paid in or gained.
            if (moved.signum() != 0) restate(trn, position, held, moved)
            position.isMoneyMovedSinceStated = false
        }
        return position
    }

    private fun valuesIn(
        pool: Position.In,
        trn: Trn,
        position: Position
    ) = currencyResolver.getMoneyValues(pool, trn.tradeCurrency, trn.portfolio, position)

    private fun restate(
        trn: Trn,
        position: Position,
        held: BigDecimal,
        moved: BigDecimal
    ) {
        val paidIn = if (held.signum() == 0) position.openedWith(moved) else position.paidInWith(trn, moved)
        if (held.signum() == 0 && position.dateValues.closed != null) {
            position.startNewCycle()
            position.dateValues.opened = trn.tradeDate
            position.dateValues.closed = null
        }
        position.quantityValues.resetTo(trn.statedBalance)
        Position.In.entries.forEach { pool ->
            val values = valuesIn(pool, trn, position)
            if (paidIn?.signum() != 0) values.pay(paidIn convertedAt trn.rateFor(pool))
            if (!position.quantityValues.hasPosition()) values.realiseCost()
            averageCost.restate(position, values)
        }
        if (!position.quantityValues.hasPosition()) position.dateValues.closed = trn.tradeDate
        if (paidIn?.signum() != 0) {
            position.distinctCurrencies().forEach {
                position.cashFlowsIn(it).add((paidIn convertedAt trn.rateFor(it))?.negate(), trn.tradeDate)
            }
        }
        position.recordDeal(DayDeal(trn.tradeDate, moved, paidIn, isRestated = true))
    }

    /** Takes what was paid in, or out when negative, onto cost. Null when that is not known. */
    private fun MoneyValues.pay(paidIn: BigDecimal?) {
        if (paidIn == null || paidIn.signum() > 0) {
            purchases = purchases plusKnown paidIn
        } else {
            sales = sales minusKnown paidIn
        }
        costBasis = costBasis plusKnown paidIn
    }

    /**
     * What a first balance was opened with: the balance itself, as nothing says that any of it was gained.
     * Null when income or a cost of the account came before it: it was then held already, at a balance nobody
     * stated.
     */
    private fun Position.openedWith(balance: BigDecimal): BigDecimal? {
        val wasHeldBefore = dateValues.closed != null
        val earned = getMoneyValues(Position.In.TRADE).let { listOf(it.dividends, it.expenses) }
        return balance.takeIf { wasHeldBefore || earned.all { it?.signum() == 0 } }
    }

    /**
     * What of the change [moved] was paid in, beyond the money recorded since the balance before:
     *
     * - nothing when any was recorded: that was the money, and the rest is gain;
     * - of a rise, what the asset's contribution config says is paid in over the time since, and no more than
     *   the rise, as it is an estimate;
     * - otherwise null, not known: a contribution can't be told from a gain, nor a withdrawal from a loss.
     */
    private fun Position.paidInWith(
        trn: Trn,
        moved: BigDecimal
    ): BigDecimal? =
        when {
            isMoneyMovedSinceStated -> {
                BigDecimal.ZERO
            }
            moved.signum() > 0 -> {
                trn.contribution
                    ?.takeIf { it.signum() != 0 }
                    ?.abs()
                    ?.min(moved)
            }
            else -> {
                null
            }
        }
}