package com.beancounter.common.model

/**
 * An asset that a total leaves out. Without a value nothing of it is in the total: not its value, nor what
 * it cost, gained or paid. With [Reason.NO_COST] only what needs its cost leaves it out.
 */
data class LeftOut(
    val assetId: String,
    val code: String,
    val name: String?,
    val reason: Reason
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
            val hasPrice = position.moneyValues[Position.In.TRADE]?.marketValue != null
            return of(position.asset, if (hasPrice) Reason.NO_RATE else Reason.NO_PRICE)
        }

        fun of(
            asset: Asset,
            reason: Reason
        ) = LeftOut(asset.id, asset.code, asset.name, reason)
    }
}