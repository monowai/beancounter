package com.beancounter.position.networth

import com.beancounter.common.model.DayFlows
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.plusKnown
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.performance.isCurrencyFromOutside
import com.beancounter.position.performance.isMoneyIn
import com.beancounter.position.performance.isSettledOutside
import com.beancounter.position.performance.moneyMovedIn
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * A portfolio's external cash flows on the valuation date, read from the trns its
 * positions are built from, so the Net Worth headline can show the day's cash flow
 * beside the market move without another read of bc-data.
 *
 * It is what the growth chart counts as money in and out, by [moneyMovedIn], and the rent and costs of a
 * holding that an account settled: they are not in the market move shown beside it.
 */
@Component
class FlowsOnDay(
    private val dateUtils: DateUtils
) {
    /**
     * [trns]' external flows dated [asAt] ("today" resolves through [DateUtils]), in
     * [portfolio]'s currency: money in summed into the inflow, money out into the outflow.
     */
    fun of(
        portfolio: Portfolio,
        trns: Collection<Trn>,
        asAt: String
    ): DayFlows {
        if (trns.isEmpty()) return DayFlows.NONE
        val day = dateUtils.getFormattedDate(asAt)
        val (credits, debits) =
            trns
                .filter { it.tradeDate == day && it.movesMoney }
                .partition { it.isMoneyIn }
        // A reversal counts against what it takes back. One that takes back more than the day's own
        // entries of its kind leaves money moved the other way.
        val paidIn = credits.map { it.moneyMovedIn(portfolio) }.sumKnown()
        val paidOut = debits.map { it.moneyMovedIn(portfolio) }.sumKnown()
        return DayFlows(
            inflow = paidIn?.max(BigDecimal.ZERO) plusKnown paidOut?.max(BigDecimal.ZERO),
            outflow = paidOut?.min(BigDecimal.ZERO) plusKnown paidIn?.min(BigDecimal.ZERO)
        )
    }

    private val Trn.movesMoney: Boolean
        get() = trnType.movesMoneyAlone || isSettledOutside || isCurrencyFromOutside
}