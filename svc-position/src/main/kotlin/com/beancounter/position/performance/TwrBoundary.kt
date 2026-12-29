package com.beancounter.position.performance

import com.beancounter.common.model.Asset
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.CashUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/**
 * The line time-weighted return draws around a portfolio: which assets it measures,
 * and which trns move money across the line as external flows rather than earn a
 * return inside it.
 */
@Component
class TwrBoundary internal constructor(
    private val leavesOut: (Asset) -> Boolean,
    private val includesAll: Boolean = false,
    /** The trades one portfolio pays or is paid for in another inside the same line: that money never crosses it. */
    internal val transfers: Set<String> = emptySet()
) {
    @Autowired
    constructor() : this({ false })

    private val cashUtils = CashUtils()

    /**
     * PRIVATE-market assets stay out of TWR unless [Asset.includeInPerformance]
     * is set: their valuations move on appraisal or snapshot cycles, not market prices.
     * Cash-like PRIVATE assets (bank accounts) are cash and always stay in.
     * One whose cost is not known is out as well: a balance that rose may have been paid in or earned.
     */
    fun isExcluded(asset: Asset): Boolean =
        leavesOut(asset) || (
            !includesAll &&
                asset.market.code == PRIVATE_MARKET &&
                !cashUtils.isCash(asset) &&
                !asset.includeInPerformance
        )

    /** Whether [trn] is of an asset time-weighted return measures, or moves money of an account it does. */
    fun measures(trn: Trn): Boolean = !isExcluded(trn.asset) || isExcludedCashLeg(trn)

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
     * Currency bought with no account named to pay for it was paid for from outside. What moves straight
     * between the outside and an asset TWR leaves out never comes in.
     */
    fun isExternalCashFlow(trn: Trn): Boolean =
        when (trn.trnType) {
            TrnType.DEPOSIT, TrnType.WITHDRAWAL -> {
                !isExcluded(trn.asset)
            }
            TrnType.INCOME -> {
                isExcludedCashLeg(trn)
            }
            TrnType.EXPENSE, TrnType.DEDUCTION -> {
                cashUtils.isCash(trn.asset) || isExcludedCashLeg(trn)
            }
            TrnType.FX_BUY -> {
                trn.isCurrencyFromOutside && !isExcluded(trn.asset)
            }
            else -> {
                false
            }
        }

    /** A trn whose trade date must be a valuation date because it carries a flow. */
    fun isFlowEvent(trn: Trn): Boolean =
        isExternalCashFlow(trn) ||
            restatesBalance(trn) ||
            isExcludedCashLeg(trn) ||
            isSettledOutside(trn) ||
            isInKindTransfer(trn)

    /** A trn of an asset left out, settled in another account: a DEPOSIT can name the account it is made on. */
    fun isExcludedCashLeg(trn: Trn): Boolean =
        isExcluded(trn.asset) &&
            TrnType.isCashImpacted(trn.trnType) &&
            trn.cashAsset?.let { toKey(it) != toKey(trn.asset) } == true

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

    companion object {
        // Matches PrivateMarketDataProvider.ID in svc-data: single latest-price
        // row, no daily history.
        const val PRIVATE_MARKET = "PRIVATE"

        /** The edge of a whole portfolio, whatever it holds. */
        internal val EVERYTHING = TwrBoundary({ false }, includesAll = true)
    }
}

/** The assets held that this line leaves out. */
internal fun TwrBoundary.leftOutHeld(positions: Positions): Set<String> =
    positions.positions.values
        .filter { it.quantityValues.hasPosition() && isExcluded(it.asset) }
        .map { it.asset.id }
        .toSet()

/** This line, with what [isLeftOut] on the outside too, and what is paid for [transfers] inside. */
internal fun TwrBoundary.leavingOut(
    transfers: Set<String> = emptySet(),
    isLeftOut: (Asset) -> Boolean
): TwrBoundary = TwrBoundary({ isExcluded(it) || isLeftOut(it) }, includesAll = true, transfers = transfers)