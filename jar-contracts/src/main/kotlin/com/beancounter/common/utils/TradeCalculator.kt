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
    private val proceeds = setOf(TrnType.SELL, TrnType.DIVI)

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
     * net of tax and fees, and anything else costs both on top.
     */
    fun amount(trnInput: TrnInput): BigDecimal {
        if (numberUtils.isSet(trnInput.tradeAmount)) return trnInput.tradeAmount
        val gross = MathUtils.multiplyAbs(trnInput.quantity, trnInput.price)
        val costs = trnInput.fees.add(trnInput.tax)
        return if (trnInput.trnType in proceeds) gross.subtract(costs) else gross.add(costs)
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