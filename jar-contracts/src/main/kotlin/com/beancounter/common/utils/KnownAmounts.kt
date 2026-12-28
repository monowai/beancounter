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
