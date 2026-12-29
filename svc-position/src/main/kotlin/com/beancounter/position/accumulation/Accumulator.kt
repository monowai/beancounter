package com.beancounter.position.accumulation

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.TrnType.BALANCE
import com.beancounter.common.model.TrnType.DEPOSIT
import com.beancounter.common.model.TrnType.DIVI
import com.beancounter.common.model.TrnType.FX_BUY
import com.beancounter.common.model.TrnType.WITHDRAWAL
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.irr.IrrCalculator
import org.springframework.context.annotation.Import
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Service to apply transaction-specific accumulation logic to positions,
 * updating their state based on the effects of each transaction.
 * @author mikeh
 * @since 2019-02-07
 */
@Service
@Import(
    DateUtils::class,
    TrnBehaviourFactory::class,
    CurrencyResolver::class,
    IrrCalculator::class
)
class Accumulator(
    private val trnBehaviourFactory: TrnBehaviourFactory
) {
    private val cashSet =
        setOf(
            BALANCE,
            FX_BUY,
            DEPOSIT,
            WITHDRAWAL
        )

    /** What moves money between a holding and its investor. Income and costs are no contribution to it. */
    private val paidInOrOut = setOf(TrnType.BUY, TrnType.SELL, TrnType.ADD, TrnType.REDUCE, DEPOSIT, WITHDRAWAL)

    /**
     * Processes a transaction and updates the corresponding position.
     * Cash transactions are handled separately to ensure accurate financial tracking.
     *
     * @param trn The transaction to be processed.
     * @param positions Collection of all positions.
     * @return Updated position based on the transaction.
     */
    fun accumulate(
        trn: Trn,
        positions: Positions
    ): Position = accumulateHolding(trn, positions).also { settle(trn, positions) }

    /** [accumulate] without its cash, which [settle] moves. */
    fun accumulateHolding(
        trn: Trn,
        positions: Positions
    ): Position {
        val position = positions.getOrCreate(trn)
        position.getMoneyValues(
            Position.In.TRADE,
            trn.tradeCurrency
        )

        // Set firstTransaction date if not already set
        if (position.dateValues.firstTransaction == null) {
            position.dateValues.firstTransaction = trn.tradeDate
        }

        if (trn.trnType !== DIVI) {
            ensureDateSequential(
                trn,
                position
            )
        }
        try {
            trnBehaviourFactory[trn.trnType].accumulate(
                trn,
                positions
            )
        } catch (e: BusinessException) {
            // A rule names what it refused; say which trn it refused it for.
            throw BusinessException("${trn.trnType} of ${trn.asset.code} on ${trn.tradeDate}: ${e.message}", e)
        }
        position.dateValues.last = latest(position.dateValues.last, trn.tradeDate)

        if (shouldAddToCashFlows(trn.trnType)) {
            position.recordCashFlow(trn)
        }
        if (trn.trnType.earnsOrCosts && !position.quantityValues.hasPosition() && trn !in positions.takenBack) {
            position.hasUnstatedPast = true
        }
        position.recordDeal(trn)
        if (trn.trnType in paidInOrOut) position.moneyMovedOn = trn.tradeDate

        trackBrokers(position, trn)

        // Note: We do NOT reset dates when sold out - they remain for display purposes.
        // Dates are only reset when re-entering a position (handled in Positions.getOrCreate)

        return position
    }

    /** Moves the cash that [trn] paid or cost, if it is not a "cash" transaction itself. */
    fun settle(
        trn: Trn,
        positions: Positions
    ) {
        cashLeg(trn)?.let { accumulateCash(trn, it, positions) }
    }

    /**
     * What each broker holds of [position] after [trn]. A split scales them all, whichever it was recorded
     * at. Units sold where they are not held show as negative, so the brokers add up to the position.
     */
    private fun trackBrokers(
        position: Position,
        trn: Trn
    ) {
        if (trn.trnType == TrnType.SPLIT) {
            position.held.replaceAll { _, quantity -> quantity.multiply(trn.quantity) }
            return
        }
        val broker = trn.broker ?: return
        when (trn.trnType) {
            TrnType.BUY, TrnType.ADD -> position.addHeld(broker.name, trn.quantity)
            TrnType.SELL, TrnType.REDUCE -> position.addHeld(broker.name, trn.quantity.negate())
            else -> Unit
        }
    }

    // Never backwards: an imported holding's earlier dividends accumulate after its ADD.
    private fun latest(
        last: LocalDate?,
        tradeDate: LocalDate
    ): LocalDate = if (last != null && last > tradeDate) last else tradeDate

    /**
     * Determines if cash accumulation should occur for a given transaction.
     *
     * @param trn The transaction to evaluate.
     * @return True if cash should be accumulated, false otherwise.
     */
    private fun impactCash(trnType: TrnType): Boolean = TrnType.isCashImpacted(trnType) && trnType !in cashSet

    /**
     * The cash asset this trn still has to move, or null when it moves none. A cash-type
     * behaviour (e.g. DEDUCTION) has already moved the trn's own position, so when the cash
     * asset is that same asset a cash leg would move the balance a second time.
     */
    private fun cashLeg(trn: Trn): Asset? {
        val cashAsset = trn.cashAsset ?: return null
        val settledByBehaviour = TrnType.isCash(trn.trnType) && toKey(cashAsset) == toKey(trn.asset)
        return if (impactCash(trn.trnType) && !settledByBehaviour) cashAsset else null
    }

    /**
     * Determines if a transaction type should contribute to periodic cash flows for IRR calculation.
     * SPLIT and BALANCE transactions don't represent actual cash movements and should be excluded.
     */
    private fun shouldAddToCashFlows(trnType: TrnType): Boolean = trnType != TrnType.SPLIT && trnType != BALANCE

    /**
     * Accumulates cash-related transactions to the corresponding position based on the transaction type.
     *
     * @param trn The transaction to be processed.
     * @param cashAsset The transaction's cash asset.
     * @param positions The collection of all positions to update.
     */
    private fun accumulateCash(
        trn: Trn,
        cashAsset: Asset,
        positions: Positions
    ) {
        val cashPosition =
            positions.getOrCreate(
                cashAsset,
                trn.tradeDate
            )

        when {
            TrnType.isCashCredited(trn.trnType) -> {
                trnBehaviourFactory[DEPOSIT].accumulate(
                    trn,
                    positions,
                    cashPosition
                )
            }
            TrnType.isCashDebited(trn.trnType) -> {
                trnBehaviourFactory[WITHDRAWAL].accumulate(
                    trn,
                    positions,
                    cashPosition
                )
            }
        }

        cashPosition.dateValues.last = trn.tradeDate
    }

    /**
     * Ensures that the transaction date is sequential and not earlier than the last recorded position date.
     *
     * @param trn The transaction to check.
     * @param position The position associated with the transaction.
     * @throws BusinessException if the transaction date is before the last recorded date of the position.
     */
    private fun ensureDateSequential(
        trn: Trn,
        position: Position
    ) {
        val tradeDate = trn.tradeDate
        val positionDate = position.dateValues.last

        if (positionDate != null && tradeDate < positionDate) {
            throw BusinessException(
                "Date sequence problem for transaction on ${trn.tradeDate} with last position date on $positionDate"
            )
        }
    }
}