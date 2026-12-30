package com.beancounter.position.accumulation

import com.beancounter.common.model.MoneyValues
import com.beancounter.common.model.TrnType
import com.beancounter.common.model.returned
import org.springframework.stereotype.Service

/**
 * Accumulates an expense recorded on a holding: a cost of holding it, which lowers its gain. It is
 * the amount the holding's cash flow takes, so that gain and IRR count the same cost.
 */
@Service
class ExpenseBehaviour(
    currencyResolver: CurrencyResolver = CurrencyResolver()
) : AmountBehaviour(currencyResolver, MoneyValues::expenses, { it.returned?.negate() }) {
    override val supportedType: TrnType
        get() = TrnType.EXPENSE
}