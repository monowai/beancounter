package com.beancounter.common.utils

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.StdSerializer
import java.math.BigDecimal

/**
 * An amount of money, held at full precision and written to JSON to the cent. Returns, growth
 * and totals are worked out from the amount held, so rounding never reaches them.
 */
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonSerialize(using = MoneySerializer::class)
annotation class Money

/** Writes a [Money] amount. */
class MoneySerializer : StdSerializer<BigDecimal>(BigDecimal::class.java) {
    override fun serialize(
        value: BigDecimal,
        gen: JsonGenerator,
        context: SerializationContext
    ) {
        gen.writeNumber(MathUtils.toMoney(value))
    }
}
