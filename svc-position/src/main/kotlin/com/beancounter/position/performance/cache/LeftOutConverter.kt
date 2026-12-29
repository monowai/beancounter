package com.beancounter.position.performance.cache

import com.beancounter.common.model.LeftOut
import com.beancounter.common.utils.BcJson
import jakarta.persistence.AttributeConverter
import tools.jackson.module.kotlin.readValue

/** Keeps the names with a series, so that one served from the cache needs no other read to say what it leaves out. */
class LeftOutConverter : AttributeConverter<List<LeftOut>, String> {
    override fun convertToDatabaseColumn(leftOut: List<LeftOut>): String =
        BcJson.objectMapper.writeValueAsString(leftOut)

    override fun convertToEntityAttribute(json: String): List<LeftOut> = BcJson.objectMapper.readValue(json)
}