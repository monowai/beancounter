package com.beancounter.common.model

import com.beancounter.common.utils.AssetKeyUtils.Companion.toKey
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.PortfolioUtils
import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal
import java.time.LocalDate
import java.util.EnumMap
import java.util.TreeMap

private typealias ByGroup<T> = Map<GroupByPreference, Map<String, T>>
private typealias GroupReturns = ByGroup<Map<Position.In, BigDecimal?>>

/**
 * What one group of holdings comes to in each view.
 *
 * @param all with what was sold out of
 * @param held of what is still held alone; null when that is all of it
 * @param traded of what is held and can be bought and sold, so without cash and property; null when that is all
 *   that is held
 */
data class GroupTotals(
    val all: Map<Position.In, Totals>,
    val held: Map<Position.In, Totals>? = null,
    val traded: Map<Position.In, Totals>? = null
)

/**
 * A container for Position objects. Position will be added when requested.
 * <pre>
 *  val positions = Positions(getPortfolio())
 *  val buyTrn = Trn(
 *     TrnType.BUY, getAsset(Market("marketCode"), "CODE"),
 *     quantity = hundred,
 *     tradeAmount = BigDecimal(2000)
 *  )
 *  assertThat(accumulator.accumulate(buyTrn, positions).quantityValues)
 *   .hasFieldOrPropertyWithValue(totalProp, hundred)
 *   .hasFieldOrPropertyWithValue(purchasedProp, hundred)
 *</pre>
 *
 * @author mikeh
 * @since 2019-02-07
 */
class Positions(
    val portfolio: Portfolio = PortfolioUtils.getPortfolio(),
    var asAt: String = DEFAULT_AS_AT,
    var positions: MutableMap<String, Position> = TreeMap(),
    var totals: MutableMap<Position.In, Totals> = EnumMap(Position.In::class.java)
) {
    companion object {
        const val DEFAULT_AS_AT = "today"

        /**
         * Get the trade currency for an asset from its AccountingType.
         */
        fun getTradeCurrency(asset: Asset): Currency = asset.accountingType?.currency ?: asset.market.currency

        /**
         * The currency of the holding [trn] is recorded on: its asset's, as a cost or an income can
         * be in another. Cash is in the currency it was moved in.
         */
        fun holdingCurrency(trn: Trn): Currency =
            if (CashUtils().isCashOrOnCashMarket(trn.asset)) {
                trn.tradeCurrency
            } else {
                getTradeCurrency(trn.asset)
            }
    }

    /**
     * The return of each group of holdings, by how they are grouped, the group's key (see [groupKey])
     * and the view's currency. Holdings are pooled as they are for [totals]. Null when a group has no
     * return, or when its trade values are in different currencies. A group of cash alone is left out.
     */
    var groupReturns: GroupReturns
        get() = groupReturnsOnRead.value
        set(value) {
            groupReturnsOnRead = lazyOf(value)
        }

    @JsonIgnore
    private var groupReturnsOnRead: Lazy<GroupReturns> = lazyOf(emptyMap())

    /**
     * The totals of each group of holdings, by how they are grouped and the group's key, by the rules of [totals].
     * Trade values in different currencies are given in the base currency, as they are there.
     */
    var groupTotals: ByGroup<GroupTotals>
        get() = groupTotalsOnRead.value
        set(value) {
            groupTotalsOnRead = lazyOf(value)
        }

    @JsonIgnore
    private var groupTotalsOnRead: Lazy<ByGroup<GroupTotals>> = lazyOf(emptyMap())

    /**
     * Has [groupReturns] worked out by [returns], and [groupTotals] by [totals], each when first read. Most
     * valuations are read for their values alone, and each return is a search over the cash flows of a group.
     */
    fun groupsFrom(
        returns: () -> GroupReturns,
        totals: () -> ByGroup<GroupTotals> = { emptyMap() }
    ) {
        groupReturnsOnRead = lazy(returns)
        groupTotalsOnRead = lazy(totals)
    }

    /** Every holding's cash flows in the portfolio's base currency, set by valuation. */
    @JsonIgnore
    val periodicCashFlows = PeriodicCashFlows()

    /** What crossed the edge of [portfolio] on the last day anything did; once valued, on the day it is valued. */
    @JsonIgnore
    var crossings: List<Crossing> = emptyList()

    /** The day's money in and out, in [portfolio]'s currency, for the Net Worth headline. */
    @get:JsonIgnore
    val flowsOnDay: DayFlows
        get() {
            val unsaid = crossings.filter { it.isUnsaid }.map { it.asset.id }.toSet()
            return DayFlows.of(crossings) {
                positions.values.any {
                    it.asset.id !in unsaid &&
                        it.isMeasuredIn(Position.In.PORTFOLIO)
                }
            }
        }

    /**
     * The entries that a later one takes back, and those that do so: together they are as if never made.
     * Compared by identity, as two entries can be alike.
     */
    @JsonIgnore
    var takenBack: Set<Trn> = emptySet()

    var isMixedCurrencies = false

    @JsonIgnore
    private val cashUtils: CashUtils = CashUtils()

    @JsonIgnore
    private val tradeCurrencies: MutableCollection<Currency> = mutableListOf()

    fun add(position: Position): Position {
        if (cashUtils.isCash(position.asset)) {
            position.quantityValues.precision = 2
        }
        positions[toKey(position.asset)] = position
        updateMixedCurrenciesFlag(position)
        return position
    }

    private fun updateMixedCurrenciesFlag(position: Position) {
        if (!isMixedCurrencies) {
            val tradeCurrency = getTradeCurrency(position.asset)
            if (!tradeCurrencies.contains(tradeCurrency)) {
                tradeCurrencies.add(tradeCurrency)
            }
            isMixedCurrencies = tradeCurrencies.size > 1
        }
    }

    /**
     * Get an existing position or create a new one without setting the opened date.
     * This overload is used during valuation where we don't want to affect date values.
     * Use getOrCreate(Trn) or getOrCreate(Asset, LocalDate) when processing transactions.
     */
    @JsonIgnore
    fun getOrCreate(asset: Asset): Position {
        val position =
            positions[toKey(asset)] ?: add(
                Position(
                    asset,
                    portfolio,
                    getTradeCurrency(asset)
                )
            )
        return position
    }

    @JsonIgnore
    operator fun contains(asset: Asset) = positions.contains(toKey(asset))

    /**
     * Get or create a position for an asset. Used for cash positions and other
     * non-transaction-based position creation where reopening detection is not needed.
     */
    @JsonIgnore
    fun getOrCreate(
        asset: Asset,
        tradeDate: LocalDate,
        tradeCurrency: Currency = getTradeCurrency(asset)
    ): Position {
        val firstTrade = !positions.containsKey(toKey(asset))
        val position =
            positions[toKey(asset)] ?: add(
                Position(
                    asset,
                    portfolio,
                    tradeCurrency
                )
            )

        // Set opened date if first trade
        if (firstTrade) {
            position.open(tradeDate)
        }

        return position
    }

    fun hasPositions() = positions.isNotEmpty()

    fun setTotal(
        valueIn: Position.In,
        totals: Totals
    ) {
        this.totals[valueIn] = totals
    }

    /**
     * This is the preferred way to getOrCreate a Position from a transaction.
     */
    @JsonIgnore
    fun getOrCreate(trn: Trn): Position {
        val firstTrade = !positions.containsKey(toKey(trn.asset))
        val position =
            positions[toKey(trn.asset)] ?: add(
                Position(
                    trn.asset,
                    portfolio,
                    holdingCurrency(trn)
                )
            )

        // A holding opens when a position-building type (BUY, not DIVI/SPLIT etc.) brings its first
        // units, or its first since a sell-out, and so does money paid into an account other than cash.
        // DIVIs can arrive after a sell-out (ex-dividend dates) and do not reopen it.
        val hasZeroQuantity = !position.quantityValues.hasPosition()
        val isPaidInto = trn.trnType == TrnType.DEPOSIT && !cashUtils.isCash(trn.asset)
        val isOpening = hasZeroQuantity && (TrnType.isPositionBuilding(trn.trnType) || isPaidInto)
        val soldOutBefore = position.dateValues.closed != null || position.quantityValues.sold.signum() != 0

        // Re-entry after a complete sell-out starts a new investment cycle. The position's
        // IRR covers only the new cycle; the closed cycles are kept for the lifetime IRR.
        // Money that moved before any units were held belongs to the first cycle.
        // Note: firstTransaction is NOT reset - it tracks the very first transaction ever for this asset
        if (isOpening && soldOutBefore) {
            position.startNewCycle()
        }

        // An ADD with a cost date opens when its cost was paid; firstTransaction, quantity,
        // splits and dividends stay on the trade date.
        if (firstTrade || isOpening) {
            position.open(trn.tradeDate, paidOn = trn.costPaidOn)
        }

        return position
    }

    fun getOrThrow(asset: Asset): Position =
        positions[toKey(asset)] ?: throw IllegalArgumentException("No position for $asset")
}