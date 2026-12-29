package com.beancounter.common.model

/**
 * An asset that a total leaves out. Without a value nothing of it is in the total: not its value, nor what
 * it cost, gained or paid. With [Reason.NO_COST] only what needs its cost leaves it out, and with
 * [Reason.NO_CHANGE] only the change on the day.
 *
 * @param debt whether what is left out is owed: an overdrawn account, or a holding worth less than nothing. The
 *   rest is then worth more than the whole can be, so a value without it, and what is a share of that value, is
 *   not shown; see [leavesOutDebt]
 */
data class LeftOut(
    val assetId: String,
    val code: String,
    val name: String?,
    val reason: Reason,
    val debt: Boolean = false
) {
    enum class Reason(
        /** Whether the total leaves out the value too. */
        val hidesValue: Boolean = true
    ) {
        /** It is held and has no price. */
        NO_PRICE,

        /** There is no exchange rate to the currency of the total. */
        NO_RATE,

        /**
         * Its value is counted, but not its gain: what was paid in, or came back, is not known. A balance was
         * stated again with no money recorded, units moved in without an amount, or a trade has no rate.
         */
        NO_COST(hidesValue = false),

        /**
         * Its value, gain and return are counted, but not its change on the day: the last price is too old to say
         * what the day changed.
         *
         * The first bc-view that reads `leftOut` knows this reason, and so does the first bc-data. The app has to
         * know it from its first version that reads `leftOut`: a reader that takes any reason but [NO_COST] for a
         * missing value would hide one that is there.
         */
        NO_CHANGE(hidesValue = false),

        /**
         * Its owner keeps it out of performance ([Asset.includeInPerformance]), and a chart has nothing else to
         * measure. Only a chart gives it: every value, total and stored figure of a portfolio counts such a holding.
         */
        NOT_MEASURED(hidesValue = false)
    }

    /** This, for a change and return that were stored without it, beside a value that counts it now. */
    fun besideItsValue(): LeftOut = if (reason.hidesValue) copy(reason = Reason.NO_COST, debt = false) else this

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

        fun of(
            asset: Asset,
            reason: Reason,
            debt: Boolean = false
        ) = LeftOut(asset.id, asset.code, asset.name, reason, debt)
    }
}

/** Whether a debt is among them. */
fun Iterable<LeftOut>.leavesOutDebt(): Boolean = any { it.debt }