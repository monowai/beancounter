package com.beancounter.marketdata.broker.reconcile

import com.beancounter.common.exception.BusinessException
import java.math.BigDecimal

/**
 * The range any amount a caller sends has. A number like 1E+999999999 is refused before any
 * arithmetic is done on it, which would write out every digit.
 */
internal object AmountRange {
    /** No amount is finer or coarser than this many decimal places. */
    private const val MAX_SCALE = 20

    /** No amount has more digits than this. */
    private const val MAX_PRECISION = 30

    /** @throws BusinessException naming the first figure of [row] that is out of range */
    fun check(row: ShownHolding) {
        check("quantity", row.quantity)
        check("cost", row.costBasis)
        check("cost per share", row.costPerShare)
        check("price", row.price)
        check("market value", row.marketValue)
        check("gain or loss", row.gainLoss)
    }

    /** @throws BusinessException naming the first figure of [confirmed] that is out of range */
    fun check(confirmed: ConfirmedHoldings) {
        check("cash balance", confirmed.cash?.amount)
        confirmed.rows.forEach { row ->
            check("quantity", row.quantity)
            check("cost", row.cost)
        }
    }

    /** @throws BusinessException when [amount], a holding's [name], is out of range */
    fun check(
        name: String,
        amount: BigDecimal?
    ) {
        if (amount == null) return
        if (amount.scale() !in -MAX_SCALE..MAX_SCALE || amount.precision() > MAX_PRECISION) {
            throw BusinessException("A holding's $name is out of range")
        }
    }
}