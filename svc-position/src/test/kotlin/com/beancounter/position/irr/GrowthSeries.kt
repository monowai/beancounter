package com.beancounter.position.irr

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** The growth of 1000 over [days] that count the same holdings throughout. */
internal fun growthOf1000(days: List<GrowthDay>): List<BigDecimal?> =
    listOf(GrowthRun(0, days.funded())).linked().map { it?.multiply(GROWTH_BASE, MathContext.DECIMAL128) }

/** These days with whether money came in since nothing was held, as a replay of a portfolio finds it. */
private fun List<GrowthDay>.funded(): List<GrowthDay> {
    var isPaidInto = false
    return map { day ->
        isPaidInto = isPaidInto || day.flow == null || day.flow.signum() > 0
        day.copy(funding = day.funding.copy(isPaidInto = isPaidInto || day.funding.isPaidInto)).also {
            if (day.value?.signum() == 0 && !day.holdsUnits) isPaidInto = false
        }
    }
}

/** What they returned by the last of them: 0.15 is 15%. */
internal fun returnOver(days: List<GrowthDay>): BigDecimal? =
    if (days.size < 2) {
        BigDecimal.ZERO
    } else {
        growthOf1000(days)
            .last()
            ?.divide(GROWTH_BASE)
            ?.subtract(BigDecimal.ONE)
            ?.setScale(6, RoundingMode.HALF_UP)
    }

/** One valued day of a portfolio, in which nothing moved unless told. */
internal fun valued(
    marketValue: BigDecimal?,
    externalCashFlow: BigDecimal? = BigDecimal.ZERO,
    holdsUnits: Boolean = false,
    valueBeforeFlow: BigDecimal? = null,
    growthValue: BigDecimal? = marketValue,
    funding: Funding = Funding()
) = GrowthDay(marketValue, externalCashFlow, valueBeforeFlow, holdsUnits, growthValue, funding)