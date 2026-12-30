package com.beancounter.position.irr

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** The growth of 1000 over [days] that count the same holdings throughout. */
internal fun growthOf1000(days: List<GrowthDay>): List<BigDecimal?> =
    listOf(GrowthRun(0, days)).linked().map { it?.multiply(GROWTH_BASE, MathContext.DECIMAL128) }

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