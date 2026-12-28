package com.beancounter.position

import org.assertj.core.api.InstanceOfAssertFactories.BIG_DECIMAL
import org.assertj.core.api.ObjectAssert
import java.math.BigDecimal

/** Asserts the amount in [property], whatever scale it is held at: amounts are only rounded when written out. */
fun <T> ObjectAssert<T>.hasAmount(
    property: String,
    amount: BigDecimal
): ObjectAssert<T> {
    extracting(property, BIG_DECIMAL).isEqualByComparingTo(amount)
    return this
}
