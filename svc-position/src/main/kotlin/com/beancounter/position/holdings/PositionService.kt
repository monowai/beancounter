package com.beancounter.position.holdings

import com.beancounter.common.contracts.PositionRequest
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.position.accumulation.AccumulationOrder
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.HoldingRates
import org.springframework.stereotype.Service

/**
 * Returns collections of positions for a Portfolio.
 *
 * @author mikeh
 * @since 2019-02-01
 */
@Service
class PositionService internal constructor(
    private val accumulator: Accumulator,
    private val holdingRates: HoldingRates
) : Position {
    override fun build(
        portfolio: Portfolio,
        positionRequest: PositionRequest
    ): PositionResponse {
        val positions = Positions(portfolio)
        holdingRates.stamp(positionRequest.trns)
        for (trn in AccumulationOrder.of(positionRequest.trns.toList())) {
            accumulator.accumulate(
                trn,
                positions
            )
        }
        return PositionResponse(positions)
    }
}