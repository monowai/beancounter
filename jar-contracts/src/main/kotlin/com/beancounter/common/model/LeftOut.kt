package com.beancounter.common.model

/**
 * An asset that a total leaves out. Without a value nothing of it is in the total: not its value, nor what
 * it cost, gained or paid. With [Reason.NO_COST] only what needs its cost leaves it out.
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
        NO_COST(hidesValue = false)
    }

    companion object {
        /** [position], which has no value in some view. Its own currency needs no rate, so it then has no price. */
        fun of(position: Position): LeftOut {
            val own = position.moneyValues[Position.In.TRADE]?.marketValue
            return of(position.asset, if (own != null) Reason.NO_RATE else Reason.NO_PRICE)
                .copy(debt = (own ?: position.quantityValues.getTotal()).signum() < 0)
        }

        fun of(
            asset: Asset,
            reason: Reason,
            debt: Boolean = false
        ) = LeftOut(asset.id, asset.code, asset.name, reason, debt)
    }
}

/** Whether a debt is among them. */
fun Iterable<LeftOut>.leavesOutDebt(): Boolean = any { it.debt }