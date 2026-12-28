package com.beancounter.common.model

/**
 * An asset that a total leaves out, because what it is worth is not known. Nothing of it is in the total:
 * not its value, nor what it cost, gained or paid.
 */
data class LeftOut(
    val assetId: String,
    val code: String,
    val name: String?,
    val reason: Reason
) {
    enum class Reason {
        /** It is held and has no price. */
        NO_PRICE,

        /** There is no exchange rate to the currency of the total. */
        NO_RATE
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