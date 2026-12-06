package com.beancounter.common.utils

import com.beancounter.common.input.TrnInput
import com.beancounter.common.model.TrnType
import org.springframework.context.annotation.Import
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Normalise critical values for a trade.
 */
@Service
@Import(NumberUtils::class)
class TradeCalculator(
    val numberUtils: NumberUtils
) {
    fun amount(
        quantity: BigDecimal,
        price: BigDecimal,
        fees: BigDecimal = BigDecimal.ZERO
    ): BigDecimal {
        var result: BigDecimal?
        result =
            MathUtils.multiplyAbs(
                quantity,
                price
            )
        if (!numberUtils.isUnset(fees)) {
            result = result.add(fees)
        }
        return MathUtils.nullSafe(result)
    }

    /**
     * The caller's trade amount when set. Otherwise proceeds (a sale, a dividend) are
     * net of tax and fees, and a purchase costs both on top. Any other type costs its
     * fees on top and leaves its tax out: tax is not part of a cash movement's amount.
     */
    fun amount(trnInput: TrnInput): BigDecimal {
        if (numberUtils.isSet(trnInput.tradeAmount)) return trnInput.tradeAmount
        val costs = trnInput.fees.add(trnInput.tax)
        return when {
            TrnType.isProceeds(trnInput.trnType) -> amount(trnInput.quantity, trnInput.price).subtract(costs)
            trnInput.trnType == TrnType.BUY -> amount(trnInput.quantity, trnInput.price, costs)
            else -> amount(trnInput.quantity, trnInput.price, trnInput.fees)
        }
    }

    fun cashFxRate(
        tradeAmount: BigDecimal,
        trnInput: TrnInput
    ): BigDecimal {
        if (numberUtils.isSet(trnInput.tradeCashRate)) {
            return trnInput.tradeCashRate
        }
        return rate(tradeAmount, trnInput)
    }

    fun baseFxRate(
        tradeAmount: BigDecimal,
        trnInput: TrnInput
    ): BigDecimal {
        if (numberUtils.isSet(trnInput.tradeBaseRate)) {
            return trnInput.tradeBaseRate
        }
        return rate(tradeAmount, trnInput)
    }

    // Cash/TradeAmount
    private fun rate(
        tradeAmount: BigDecimal,
        trnInput: TrnInput
    ): BigDecimal =
        MathUtils
            .divide(
                trnInput.cashAmount,
                tradeAmount
            ).abs()
}