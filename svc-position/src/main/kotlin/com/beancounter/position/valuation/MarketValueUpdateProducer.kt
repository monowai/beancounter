package com.beancounter.position.valuation

import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.isUnpriced
import com.beancounter.common.model.setMarketValue
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.MathUtils.Companion.toMoney
import org.slf4j.LoggerFactory
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.messaging.MessagingException
import org.springframework.messaging.support.MessageBuilder
import org.springframework.stereotype.Service
import java.math.BigDecimal

/** Whole digits bc-data has room for. A longer return, of a trade resold within days, is stored as unknown. */
private const val STORED_IRR_DIGITS = 9

/**
 * Publishes a portfolio's market value to bc-data after a valuation, which stores
 * it on the portfolio.
 */
@Service
class MarketValueUpdateProducer(
    private val streamBridge: StreamBridge,
    private val dateUtils: DateUtils
) {
    private val log = LoggerFactory.getLogger(MarketValueUpdateProducer::class.java)

    /**
     * Publishes [valued]'s market value when it is today's valuation; a historical
     * one is never published. A holding no price was found for is left out of all of it and
     * named in the log; when that is every holding, nothing is known and the value stored
     * before stays, with its date. Only a single portfolio's closing valuation,
     * built from its own transactions, reaches here: an aggregate belongs to no
     * portfolio, a live (delayed-quote) valuation is display only, and positions sent
     * by a caller are not known to be the portfolio's.
     *
     * Market value is sent in portfolio.base currency; the frontend converts for display.
     */
    fun publish(valued: Positions) {
        if (!dateUtils.isToday(valued.asAt)) return
        if (valued.unpriced.isNotEmpty()) {
            val known = valued.positions.values.any { it.quantityValues.hasPosition() && !valued.isUnpriced(it) }
            log.warn(
                "Market value of portfolio {} {}, no price for: {}",
                valued.portfolio.code,
                if (known) "is of its other holdings" else "not updated",
                valued.unpriced.map { it.code }
            )
            if (!known) return
        }
        // Best effort, like the send: a payload that cannot be built never fails the valuation.
        runCatching { payload(valued) }
            .onSuccess(::sendMessage)
            .onFailure { log.error("Market value update for portfolio {} not built", valued.portfolio.code, it) }
    }

    /** [valued]'s market value as the portfolio update bc-data stores, in portfolio.base. */
    private fun payload(valued: Positions): Portfolio {
        val portfolio = valued.portfolio
        val baseTotals = valued.totals[Position.In.BASE]
        val marketValue = toMoney(baseTotals?.marketValue ?: BigDecimal.ZERO)
        val irr =
            baseTotals?.irr?.takeIf { it.precision() - it.scale() <= STORED_IRR_DIGITS }
        val gainOnDay = toMoney(valued.gainOnDay(Position.In.BASE))
        val valuedAt = dateUtils.getDate(valued.asAt)

        log.trace(
            "Sending MV update: portfolio={}, base={}, marketValue={}, gainOnDay={}, valuedAt={}",
            portfolio.code,
            portfolio.base.code,
            marketValue,
            gainOnDay,
            valuedAt
        )
        return portfolio.setMarketValue(marketValue, irr, gainOnDay, assetClassification(valued), valuedAt)
    }

    fun sendMessage(payload: Portfolio) {
        try {
            val message =
                MessageBuilder
                    .withPayload(payload)
                    .build()
            if (!streamBridge.send("portfolioMarketValue-out-0", message)) {
                log.error("StreamBridge returned false for portfolio market value update: {}", payload.code)
            }
        } catch (e: MessagingException) {
            log.error("Failed to send market value update for portfolio {}: {}", payload.code, e.message)
        }
    }

    /** BASE market value summed by each position's effectiveReportCategory. */
    private fun assetClassification(positions: Positions): Map<String, BigDecimal> =
        positions.positions.values
            .filterNot(positions::isUnpriced)
            .groupBy { it.asset.effectiveReportCategory }
            .mapValues { (_, positionsInCategory) ->
                positionsInCategory
                    .mapNotNull { it.moneyValues[Position.In.BASE]?.marketValue }
                    .fold(BigDecimal.ZERO) { acc, value -> acc.add(value) }
            }
}