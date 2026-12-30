package com.beancounter.position.irr

import java.math.BigDecimal
import java.math.RoundingMode

/** The growth of 1000 over [snapshots] that count the same holdings throughout. */
internal fun TwrCalculator.calculateSeries(snapshots: List<GrowthDay>): List<BigDecimal?> =
    calculateRuns(listOf(GrowthRun(0, snapshots)))

/** What they returned by the last of them: 0.15 is 15%. */
internal fun TwrCalculator.calculate(snapshots: List<GrowthDay>): BigDecimal? =
    if (snapshots.size < 2) {
        BigDecimal.ZERO
    } else {
        calculateSeries(snapshots)
            .last()
            ?.divide(TwrCalculator.GROWTH_BASE)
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