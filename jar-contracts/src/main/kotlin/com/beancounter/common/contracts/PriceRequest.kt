package com.beancounter.common.contracts

import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.DateUtils.Companion.TODAY
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import java.math.BigDecimal
import java.time.LocalDate

/**
 * [splits], by asset id, are those the units of the caller are restated for. A price from before one, which is
 * the last there is or that of an earlier [date], comes back per unit of after it.
 */
data class PriceRequest(
    val date: String = TODAY,
    val assets: List<PriceAsset> = listOf(),
    val currentMode: Boolean = date == TODAY,
    val closePrice: BigDecimal = BigDecimal.ZERO,
    @field:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val splits: Map<String, List<SplitEvent>> = emptyMap()
) {
    @JsonIgnore
    var resolvedAsset: Asset? = null

    companion object {
        @JvmStatic
        fun of(
            date: String = TODAY,
            assets: Collection<AssetInput>,
            currentMode: Boolean = true
        ): PriceRequest =
            PriceRequest(
                date,
                assets.map { parse(it) },
                currentMode
            )

        @JvmStatic
        fun of(assetInput: AssetInput): PriceRequest =
            PriceRequest(
                TODAY,
                listOf(parse(assetInput))
            )

        private fun parse(input: AssetInput): PriceAsset =
            PriceAsset(
                market = input.market,
                code = input.code
            )

        private fun parse(asset: Asset): PriceAsset =
            PriceAsset(
                asset.market.code,
                asset.code,
                assetId = asset.id
            )

        @JvmStatic
        fun of(
            asset: Asset,
            date: String = TODAY
        ): PriceRequest =
            PriceRequest(
                date,
                listOf(PriceAsset(asset))
            )

        /**
         * What was sold out of on [day], or since a price that still stands for it, gained or lost with that
         * price. Anything sold before did neither, and needs none.
         */
        private fun Position.isDealtBy(day: LocalDate): Boolean =
            deals.any { it.date >= day.minusDays(DateUtils.MAX_CARRIED_DAYS) }

        fun of(
            date: String,
            positions: Positions,
            currentMode: Boolean = true,
            includeZeroQuantity: Boolean = false
        ): PriceRequest {
            val day = DateUtils().getFormattedDate(date)
            val toPrice =
                positions.positions.values
                    .filter { includeZeroQuantity || it.quantityValues.hasPosition() || it.isDealtBy(day) }
            return PriceRequest(date, toPrice.map { parse(it.asset) }, currentMode, splits = splitsOf(toPrice))
        }

        /** By asset id; what never split is left out. */
        fun splitsOf(positions: Collection<Position>): Map<String, List<SplitEvent>> =
            positions.filter { it.splits.isNotEmpty() }.associate { it.asset.id to it.splits.toList() }
    }
}