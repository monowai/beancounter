package com.beancounter.position.valuation

import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.input.TrustedTrnQuery
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.DateUtils

/**
 * Valuation services are responsible for computing
 * the market value of Positions.
 *
 * @author mikeh
 * @since 2019-02-24
 */
interface Valuation {
    fun build(
        portfolio: Portfolio,
        valuationDate: String
    ): PositionResponse

    fun build(trnQuery: TrustedTrnQuery): PositionResponse

    /**
     * [portfolio]'s positions, built from its own transactions. With [value] they are valued, and
     * today's value is published for bc-data to store.
     */
    fun getPositions(
        portfolio: Portfolio,
        valuationDate: String = DateUtils.TODAY,
        value: Boolean
    ): PositionResponse

    /**
     * Aggregates positions across all of [request]'s portfolios into a single view.
     * Positions for the same asset from different portfolios are combined.
     */
    fun getAggregatedPositions(request: AggregateValuationRequest): PositionResponse

    /**
     * Values positions. This should also set the Asset details as the caller has only
     * minimal knowledge.  MarketData contains asset and market details
     *
     * Only answers: nothing is published, as the caller chose the positions.
     *
     * @param positions to value
     * @return positions with values and hydrated Asset objects
     */
    fun value(positions: Positions): PositionResponse
}