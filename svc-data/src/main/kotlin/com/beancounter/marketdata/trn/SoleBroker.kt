package com.beancounter.marketdata.trn

import com.beancounter.common.model.Broker
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.trn.broker.BrokerHoldingAggregation
import java.time.LocalDate

/**
 * The broker a corporate event belongs to, when that is unambiguous. svc-event knows the
 * portfolio and asset but not the broker, so its dividends and splits arrive with none. When
 * the portfolio's holding of the asset at the event's date sits at one broker only, the event
 * is that broker's; otherwise the owner chooses. A broker the holding was sold out of, or a
 * broker-less holding since sold, does not count.
 */
object SoleBroker {
    private val HOLDING_TYPES = listOf(TrnType.BUY, TrnType.ADD, TrnType.SELL, TrnType.REDUCE, TrnType.SPLIT)
    private val EVENT_TYPES = setOf(TrnType.DIVI, TrnType.SPLIT)

    /** Whether [type] is an event that arrives without a broker. */
    fun isEvent(type: TrnType): Boolean = type in EVENT_TYPES

    fun of(
        trnRepository: TrnRepository,
        portfolioId: String,
        assetId: String,
        date: LocalDate
    ): Broker? {
        val trns = trnRepository.findHoldingTrns(portfolioId, assetId, date, HOLDING_TYPES)
        // A split scales whatever each broker holds, so every broker's replay applies them all.
        val (splits, trades) = trns.partition { it.trnType == TrnType.SPLIT }
        val holders =
            trades
                .groupBy { it.broker?.id }
                .filterValues { BrokerHoldingAggregation.assetHolding(assetId, it + splits) != null }
                .values
                .singleOrNull()
        return holders?.first()?.broker
    }
}