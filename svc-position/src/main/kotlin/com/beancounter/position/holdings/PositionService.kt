package com.beancounter.position.holdings

import com.beancounter.common.contracts.PositionRequest
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.position.accumulation.AccumulationOrder
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.accumulation.HoldingRates
import com.beancounter.position.accumulation.expecting
import com.beancounter.position.performance.EdgeCrossings
import org.springframework.stereotype.Service

/**
 * Returns collections of positions for a Portfolio.
 *
 * @author mikeh
 * @since 2019-02-01
 */
@Service
class PositionService internal constructor(
    accumulator: Accumulator,
    private val holdingRates: HoldingRates
) : Position {
    private val edge = EdgeCrossings(accumulator)

    override fun build(
        portfolio: Portfolio,
        positionRequest: PositionRequest
    ): PositionResponse {
        val positions = Positions(portfolio).expecting(positionRequest.trns)
        holdingRates.stamp(positionRequest.trns)
        for (step in AccumulationOrder.of(positionRequest.trns.toList())) {
            edge.record(step, positions)
        }
        return PositionResponse(positions)
    }
}