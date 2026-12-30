package com.beancounter.common.model

import com.beancounter.common.utils.Money
import com.beancounter.common.utils.minusKnown
import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal
import java.math.MathContext

/**
 * Summary Money Values used for financial calculations. Amounts are held at full precision; see [Money].
 * An amount is null when something it is made of is not known, such as a trade with no rate into [currency].
 *
 * @author mikeh
 * @since 2019-01-28
 */
data class MoneyValues(
    val currency: Currency
) {
    @get:Money
    var dividends: BigDecimal? = BigDecimal.ZERO

    /** Costs of holding this, recorded on it as an EXPENSE or DEDUCTION; they lower [totalGain]. */
    @get:Money
    var expenses: BigDecimal? = BigDecimal.ZERO

    // Cost in Currency terms
    @get:Money
    var costValue: BigDecimal? = BigDecimal.ZERO

    // Internal accounting - tracks the basis used for computing cost.
    @get:Money
    var costBasis: BigDecimal? = BigDecimal.ZERO

    @get:Money
    var fees: BigDecimal = BigDecimal.ZERO

    @get:Money
    var purchases: BigDecimal? = BigDecimal.ZERO

    @get:Money
    var sales: BigDecimal? = BigDecimal.ZERO

    /** What is held is worth. Null when it is held and its price is not known. */
    @get:Money
    var marketValue: BigDecimal? = BigDecimal.ZERO

    // Cash reserved by PROPOSED (unsettled) cash legs that will move this cash
    // asset once they settle. Signed and in the same currency/bucket as
    // marketValue, so marketValue + earmarked = the "nominal" balance. Zero for
    // non-cash positions.
    @get:Money
    var earmarked: BigDecimal? = BigDecimal.ZERO

    /** Share of the portfolio's known value, as a ratio. Null when [marketValue] is not known. */
    var weight: BigDecimal? = BigDecimal.ZERO
    var irr: BigDecimal? = null

    /** IRR over every cycle the asset has been held; [irr] covers only the current holding. */
    var lifetimeIrr: BigDecimal? = null

    /** Total gain over everything paid in, as a ratio. Null when nothing was paid in. */
    var roi: BigDecimal? = null
    var priceData: PriceData = PriceData()
    var averageCost: BigDecimal? = BigDecimal.ZERO

    /**
     * How much gain has been realised for the position.
     */
    @get:Money
    var realisedGain: BigDecimal? = BigDecimal.ZERO

    /** Null when [marketValue] or [costValue] is not known. */
    @get:Money
    var unrealisedGain: BigDecimal? = BigDecimal.ZERO

    /** [realisedGain] + [unrealisedGain] + [dividends] - [expenses]. Null when it is not known. */
    @get:Money
    var totalGain: BigDecimal? = BigDecimal.ZERO

    /** Null when [marketValue] or the price before today's is not known. */
    @get:Money
    var gainOnDay: BigDecimal? = BigDecimal.ZERO

    /**
     * How far the holding moved on the day, as a ratio: what its price did. Null when that is not known, as with
     * a price too old to say, or for a balance stated again that day, which moves while its price does not.
     */
    var changeOnDayPercent: BigDecimal? = null

    /**
     * A disposal of [disposed] out of the [held] quantity takes its share of the cost with it.
     *
     * @return the cost that left; null when it is not known
     */
    fun relieveCost(
        disposed: BigDecimal,
        held: BigDecimal
    ): BigDecimal? {
        if (held.signum() == 0) return BigDecimal.ZERO
        val relieved = costBasis?.multiply(disposed)?.divide(held, MathContext.DECIMAL128)
        costBasis = costBasis minusKnown relieved
        return relieved
    }

    /**
     * Whether all that was paid in and came back is known. What cost and gain are worked out from is then
     * known too, but for [marketValue].
     */
    @JsonIgnore
    fun isCostKnown(): Boolean =
        listOf(purchases, sales, costBasis, realisedGain, dividends, expenses).none { it == null }

    /** Whether all that was paid in is known. What came back since need not be. */
    @JsonIgnore
    fun isPaidInKnown(): Boolean = purchases != null && costBasis != null

    /** Nothing is held any more: what is left of the cost was not returned, or more than it was. */
    fun realiseCost() {
        realisedGain = realisedGain minusKnown costBasis
        costBasis = BigDecimal.ZERO
    }

    fun resetCosts() {
        averageCost = BigDecimal.ZERO
        costValue = BigDecimal.ZERO
        costBasis = BigDecimal.ZERO
    }
}