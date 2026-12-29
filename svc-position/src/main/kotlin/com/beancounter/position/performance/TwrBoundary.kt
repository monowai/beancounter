package com.beancounter.position.performance

import com.beancounter.common.model.Asset
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.rateFor
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.convertedAt
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * The line time-weighted return draws around a portfolio: which assets it measures,
 * and which trns move money across the line as external flows rather than earn a
 * return inside it.
 */
@Component
class TwrBoundary internal constructor(
    private val leftOut: Set<String>
) {
    @Autowired
    constructor() : this(emptySet())

    private val cashUtils = CashUtils()

    /**
     * PRIVATE-market assets stay out of TWR unless [Asset.includeInPerformance]
     * is set: their valuations move on appraisal or snapshot cycles, not market prices.
     * Cash-like PRIVATE assets (bank accounts) are cash and always stay in.
     * One whose cost is not known is out as well: a balance that rose may have been paid in or earned.
     */
    fun isExcluded(asset: Asset): Boolean =
        asset.id in leftOut ||
            (asset.market.code == PRIVATE_MARKET && !cashUtils.isCash(asset) && !asset.includeInPerformance)

    /** The positions time-weighted return measures that hold any units. */
    fun held(positions: Positions): List<Position> =
        positions.positions.values.filter { it.quantityValues.hasPosition() && !isExcluded(it.asset) }

    /** Whether time-weighted return measures [asset], and [positions] hold less than none of it. */
    fun owes(
        positions: Positions,
        asset: Asset
    ): Boolean =
        !isExcluded(asset) && (
            positions.positions[toKey(asset)]
                ?.quantityValues
                ?.getTotal()
                ?.signum() ?: 0
        ) < 0

    /**
     * Money entering or leaving the portfolio from outside, which breaks a TWR sub-period. BUY and
     * SELL are internal (cash <-> equity) and don't. An expense or a deduction recorded on cash (a tax)
     * is one, and so is income or a cost of an asset TWR leaves out, settled in cash it measures. What an
     * asset it measures earned or cost is return, and so is the interest on cash (GIPS 2020 glossary,
     * total return): a salary is a DEPOSIT.
     * Currency bought with no account named to pay for it was paid for from outside.
     */
    fun isExternalCashFlow(trn: Trn): Boolean =
        when (trn.trnType) {
            TrnType.DEPOSIT, TrnType.WITHDRAWAL -> {
                true
            }
            TrnType.INCOME -> {
                isExcludedCashLeg(trn)
            }
            TrnType.EXPENSE, TrnType.DEDUCTION -> {
                cashUtils.isCash(trn.asset) || isExcludedCashLeg(trn)
            }
            TrnType.FX_BUY -> {
                trn.isCurrencyFromOutside
            }
            else -> {
                false
            }
        }

    /** A trn whose trade date must be a valuation date because it carries a flow. */
    fun isFlowEvent(trn: Trn): Boolean =
        isExternalCashFlow(trn) ||
            (trn.trnType == TrnType.BALANCE && !isExcluded(trn.asset)) ||
            isExcludedCashLeg(trn) ||
            isSettledOutside(trn) ||
            isInKindTransfer(trn)

    fun isExcludedCashLeg(trn: Trn): Boolean =
        isExcluded(trn.asset) && trn.cashAsset != null && TrnType.isCashImpacted(trn.trnType)

    /**
     * A cash-impacting trade in an included asset that names no cash asset: the
     * accumulator moves no cash for it, so the money passed outside the portfolio.
     */
    fun isSettledOutside(trn: Trn): Boolean = trn.isSettledOutside && !isExcluded(trn.asset)

    /** An ADD or REDUCE of an included asset: units moved in or out without cash. */
    fun isInKindTransfer(trn: Trn): Boolean =
        (trn.trnType == TrnType.ADD || trn.trnType == TrnType.REDUCE) && !isExcluded(trn.asset)

    /** A BALANCE on an included asset: it restates what the holding comes to. */
    fun restatesBalance(trn: Trn): Boolean = trn.trnType == TrnType.BALANCE && !isExcluded(trn.asset)

    /**
     * The basis a trn that [restatesBalance] restates, in portfolio currency: the
     * balance itself for cash, what was paid in otherwise. Null for any other trn, and without a rate to
     * portfolio currency.
     */
    fun balanceBasis(
        trn: Trn,
        positions: Positions
    ): BigDecimal? {
        if (!restatesBalance(trn)) return null
        val position = positions.getOrCreate(trn)
        return if (cashUtils.isCash(trn.asset)) {
            position.quantityValues.getTotal() convertedAt trn.rateFor(Position.In.PORTFOLIO)
        } else {
            position.moneyValues[Position.In.PORTFOLIO]?.purchases
        }
    }

    companion object {
        // Matches PrivateMarketDataProvider.ID in svc-data: single latest-price
        // row, no daily history.
        const val PRIVATE_MARKET = "PRIVATE"
    }
}

/** This line, with the assets [leftOut] names on the outside too. */
internal fun TwrBoundary.leavingOut(leftOut: List<LeftOut>): TwrBoundary =
    if (leftOut.isEmpty()) this else TwrBoundary(leftOut.map { it.assetId }.toSet())