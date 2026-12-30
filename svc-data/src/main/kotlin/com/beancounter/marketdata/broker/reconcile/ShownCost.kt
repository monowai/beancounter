package com.beancounter.marketdata.broker.reconcile

import java.math.BigDecimal

/**
 * What a shown holding cost.
 *
 * @property total the cost of the whole holding
 * @property estimated [total] is what the holding is worth, not what was paid for it
 */
internal data class ShownCost(
    val total: BigDecimal,
    val estimated: Boolean
) {
    companion object {
        private const val DOLLAR_SIGN = "$"

        /** The currencies a statement prints with a bare "$". */
        private val DOLLARS = setOf("USD", "AUD", "CAD", "HKD", "NZD", "SGD")

        /** The total cost as printed: the cost basis, else cost per share x quantity. */
        fun printed(row: ShownHolding): BigDecimal? =
            row.costBasis ?: row.quantity?.let { row.costPerShare?.multiply(it) }

        /**
         * The cost of [quantity] of [asset] as printed, else its value less its gain, else, when
         * [closes] are given, what it is worth: its printed value, else its printed price, else
         * its close, by asset id. A value or price printed in another currency than the asset
         * trades in is never used, nor is a price from a market quoted in pence, as statements
         * print those both ways: it would be recorded at the wrong size.
         */
        fun of(
            row: ShownHolding,
            quantity: BigDecimal,
            asset: FoundAsset,
            closes: Map<String, BigDecimal>?
        ): ShownCost? {
            val usable = inTradeCurrency(row, asset)
            val value = row.marketValue.takeIf { usable }
            val paid = printed(row) ?: lessGain(value, row.gainLoss)
            return when {
                paid != null -> {
                    ShownCost(paid, estimated = false)
                }
                closes == null -> {
                    null
                }
                else -> {
                    val price = row.price.takeIf { usable && !asset.quotedInPence } ?: closes[asset.id]
                    val worth = value ?: price?.multiply(quantity)
                    worth?.takeIf { it.signum() >= 0 }?.let { ShownCost(it, estimated = true) }
                }
            }
        }

        /** Only a close can say what [row] cost: nothing usable is printed. */
        fun needsClose(
            row: ShownHolding,
            asset: FoundAsset
        ): Boolean = row.quantity != null && of(row, row.quantity, asset, emptyMap()) == null

        /** A gain above the value is a misread: nothing costs less than zero. */
        private fun lessGain(
            value: BigDecimal?,
            gainLoss: BigDecimal?
        ): BigDecimal? = gainLoss?.let { value?.subtract(it) }?.takeIf { it.signum() >= 0 }

        /**
         * Nothing printed, or a bare "$" for an asset in dollars, is taken as the asset's own
         * currency. Anything else must be its ISO code exactly: GBp is pence, not GBP.
         */
        private fun inTradeCurrency(
            row: ShownHolding,
            asset: FoundAsset
        ): Boolean {
            val printed = row.currency?.trim().orEmpty()
            return asset.currency != null &&
                (
                    printed.isEmpty() ||
                        printed == asset.currency ||
                        (printed == DOLLAR_SIGN && asset.currency in DOLLARS)
                )
        }
    }
}