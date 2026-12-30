package com.beancounter.common.model

import com.fasterxml.jackson.annotation.JsonIgnore

/**
 * An asset that a total leaves out. Without a value nothing of it is in the total: not its value, nor what
 * it cost, gained or paid. With [Reason.NO_COST] only what needs its cost leaves it out, and with
 * [Reason.NO_CHANGE] only the change on the day.
 *
 * @param debt whether what is left out is owed: an overdrawn account, or a holding worth less than nothing. The
 *   rest is then worth more than the whole can be, so a value without it, and what is a share of that value, is
 *   not shown; see [leavesOutDebt]
 * @param figures the figures it is not in, for this reason or another. One that was stored without them is out of
 *   those that its reason always leaves it out of
 */
data class LeftOut(
    val assetId: String,
    val code: String,
    val name: String?,
    val reason: Reason,
    val debt: Boolean = false,
    val figures: Set<Figure> = reason.figures
) {
    /** What a total says of its holdings. */
    enum class Figure {
        /** What they are worth, and what is a share of it. */
        VALUE,

        /** What was paid in, gained and returned. */
        GAIN,

        /** What they paid out: dividends and interest. */
        INCOME,

        /** What the day changed. */
        CHANGE
    }

    /** Whether the total leaves out the value too. */
    @get:JsonIgnore
    val hidesValue: Boolean get() = Figure.VALUE in figures

    enum class Reason(
        /** What it always leaves an asset out of. */
        val figures: Set<Figure>
    ) {
        /** It is held and has no price. */
        NO_PRICE(setOf(Figure.VALUE, Figure.GAIN, Figure.CHANGE)),

        /** There is no exchange rate to the currency of the total. */
        NO_RATE(setOf(Figure.VALUE, Figure.GAIN, Figure.CHANGE)),

        /**
         * Its value is counted, but not its gain: what was paid in, or came back, is not known. A balance was
         * stated again with no money recorded, units moved in without an amount, or a trade has no rate.
         */
        NO_COST(setOf(Figure.GAIN)),

        /**
         * Its value, gain and return are counted, but not its change on the day: the last price is too old to say
         * what the day changed.
         *
         * The first bc-view that reads `leftOut` knows this reason, and so does the first bc-data. The app has to
         * know it from its first version that reads `leftOut`: a reader that takes any reason but [NO_COST] for a
         * missing value would hide one that is there.
         */
        NO_CHANGE(setOf(Figure.CHANGE)),

        /**
         * Its owner keeps it out of performance ([Asset.includeInPerformance]), and a chart has nothing else to
         * measure. Only a chart gives it: every value, total and stored figure of a portfolio counts such a holding.
         */
        NOT_MEASURED(setOf(Figure.GAIN))
    }

    /** This, for a change and return that were stored without it, beside a value that counts it now. */
    fun besideItsValue(): LeftOut =
        if (hidesValue) copy(reason = Reason.NO_COST, debt = false, figures = figures - Figure.VALUE) else this

    companion object {
        /** [position], which has no value in some view. Its own currency needs no rate, so it then has no price. */
        fun of(position: Position): LeftOut {
            val values = position.moneyValues[Position.In.TRADE]
            val own = values?.marketValue
            // Without a price what cancels out is still worth nothing.
            return of(
                position.asset,
                if (own != null &&
                    values.priceData.close != null
                ) {
                    Reason.NO_RATE
                } else {
                    Reason.NO_PRICE
                }
            ).copy(debt = (own ?: position.quantityValues.getTotal()).signum() < 0)
        }

        /** [position], whose change on the day is not known. A balance stated again hides what was paid in too. */
        fun ofChange(position: Position): LeftOut =
            of(position.asset, if (position.restatedOnDay) Reason.NO_COST else Reason.NO_CHANGE)
                .copy(figures = setOf(Figure.CHANGE))

        /** [asset], of which some of what it paid out is not known. */
        fun ofIncome(asset: Asset): LeftOut = of(asset, Reason.NO_COST).copy(figures = setOf(Figure.INCOME))

        fun of(
            asset: Asset,
            reason: Reason,
            debt: Boolean = false
        ) = LeftOut(asset.id, asset.code, asset.name, reason, debt)
    }
}

/** Whether a debt is among them. */
fun Iterable<LeftOut>.leavesOutDebt(): Boolean = any { it.debt }