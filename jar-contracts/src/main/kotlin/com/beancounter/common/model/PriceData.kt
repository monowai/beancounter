package com.beancounter.common.model

import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.MathUtils
import com.beancounter.common.utils.MathUtils.Companion.multiplyPrice
import com.beancounter.common.utils.NumberUtils
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Representation of market data information pertaining to the price of an asset.
 */
data class PriceData(
    @param:JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = DateUtils.FORMAT
    )
    var priceDate: LocalDate = LocalDate.now(),
    /** This, [close], [low] and [high]: null when the asset is held and no price or rate was found for it. */
    var open: BigDecimal? = BigDecimal.ZERO,
    var close: BigDecimal? = BigDecimal.ZERO,
    var low: BigDecimal? = BigDecimal.ZERO,
    var high: BigDecimal? = BigDecimal.ZERO,
    /** Null when the price before this one is not known, and so are [change] and [changePercent]. */
    var previousClose: BigDecimal? = BigDecimal.ZERO,
    var change: BigDecimal? = BigDecimal.ZERO,
    var changePercent: BigDecimal? = BigDecimal.ZERO,
    var volume: Int = 0
) {
    companion object {
        /** Nothing is known of the price. */
        fun unknown() =
            PriceData(
                open = null,
                close = null,
                low = null,
                high = null,
                previousClose = null,
                change = null,
                changePercent = null
            )

        fun of(marketData: MarketData): PriceData =
            of(
                marketData,
                BigDecimal.ONE
            )

        fun of(
            mktData: MarketData,
            rate: BigDecimal
        ): PriceData {
            val result =
                PriceData(
                    mktData.priceDate,
                    multiplyPrice(
                        mktData.open,
                        rate
                    ),
                    multiplyPrice(
                        mktData.close,
                        rate
                    ),
                    multiplyPrice(
                        mktData.low,
                        rate
                    ),
                    multiplyPrice(
                        mktData.high,
                        rate
                    ),
                    multiplyPrice(
                        mktData.previousClose,
                        rate
                    ),
                    multiplyPrice(
                        mktData.change,
                        rate
                    ),
                    mktData.changePercent,
                    mktData.volume
                )

            val hasValidConversionRate = MathUtils.hasValidRate(rate) && rate != BigDecimal.ONE
            val hasPriceData = numberUtils.isSet(mktData.previousClose) && numberUtils.isSet(mktData.close)
            if (hasValidConversionRate && hasPriceData) {
                // For currency conversion, we need to convert the change amount
                // but keep the changePercent the same (percentage doesn't change with currency)
                result.change = multiplyPrice(price = mktData.change, rate = rate)
                // changePercent remains the same as it's already a percentage
            }
            return result
        }

        private val numberUtils = NumberUtils()
    }
}