package com.beancounter.common.utils

import java.math.BigDecimal

/** What [combine] makes of [a] and [b]. Null, not known, when either is. */
inline fun <A : Any, B : Any, R> bothKnown(
    a: A?,
    b: B?,
    combine: (A, B) -> R
): R? = if (a == null || b == null) null else combine(a, b)

/** The amounts added up. Null when one of them is not known: a sum that leaves it out is wrong. */
fun Iterable<BigDecimal?>.sumKnown(): BigDecimal? =
    fold<BigDecimal?, BigDecimal?>(BigDecimal.ZERO) { sum, amount -> bothKnown(sum, amount, BigDecimal::add) }

/** This plus [amount]. Null when either is not known. */
infix fun BigDecimal?.plusKnown(amount: BigDecimal?): BigDecimal? = bothKnown(this, amount, BigDecimal::add)

/** This less [amount]. Null when either is not known. */
infix fun BigDecimal?.minusKnown(amount: BigDecimal?): BigDecimal? = bothKnown(this, amount, BigDecimal::subtract)

/**
 * This taken to another currency at [rate], at full precision: amounts are rounded where they are
 * shown, never on the way there. Null when the amount is not known, or there is no [rate]; a rate of
 * zero is one that was never recorded. Nothing is nothing in every currency, so it needs no rate.
 */
infix fun BigDecimal?.convertedAt(rate: BigDecimal?): BigDecimal? =
    when {
        this == null || signum() == 0 -> this
        rate == null || rate.signum() == 0 -> null
        else -> multiply(rate)
    }