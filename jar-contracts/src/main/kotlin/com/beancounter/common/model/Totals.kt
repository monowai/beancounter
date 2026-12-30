package com.beancounter.common.model

import com.beancounter.common.utils.Money
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.changePercent
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal

/**
 * What the holdings come to in [currency]. One whose value is not known is in none of the figures and is
 * named in [leftOut]. A figure is null when all that is held is left out, or when a holding that counts has
 * an unknown part in it, such as a cost nobody stated.
 */
data class Totals(
    val currency: Currency,
    @get:Money
    var marketValue: BigDecimal? = BigDecimal.ZERO,
    @get:Money
    var purchases: BigDecimal? = BigDecimal.ZERO,
    @get:Money
    var sales: BigDecimal? = BigDecimal.ZERO,
    @get:Money
    var cash: BigDecimal? = BigDecimal.ZERO,
    @get:Money
    var income: BigDecimal? = BigDecimal.ZERO,
    @get:Money
    var gain: BigDecimal? = BigDecimal.ZERO,
    var irr: BigDecimal? = null,
    /** Change on day across every position, in [currency]. */
    @get:Money
    var gainOnDay: BigDecimal? = BigDecimal.ZERO,
    var leftOut: List<LeftOut> = emptyList(),
    /**
     * What is worth now what [gainOnDay] is the change of: [marketValue] without the balances stated again that
     * day. Null when nothing else is held.
     */
    @get:Money
    var gainOnDayValue: BigDecimal? = marketValue,
    /** What is still held cost, cash included, without the holdings whose gain is not known. */
    @get:Money
    var costValue: BigDecimal? = null,
    /** The part of [gain] that was realised, beside [unrealisedGain] and what was earned. */
    @get:Money
    var realisedGain: BigDecimal? = null,
    @get:Money
    var unrealisedGain: BigDecimal? = null,
    /** Share of the known value of all that is held, as a ratio; see [MoneyValues.weight]. */
    var weight: BigDecimal? = null
) {
    /** [gainOnDay] against the value before it, in percentage points. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    fun getGainOnDayPercent(): BigDecimal? = bothKnown(gainOnDay, gainOnDayValue, ::changePercent)
}

/** What these positions are worth in [view]. Null when that is not known; without totals nothing is held. */
fun Positions.marketValueIn(view: Position.In): BigDecimal? {
    val totals = totals[view]
    return if (totals == null) BigDecimal.ZERO else totals.marketValue
}