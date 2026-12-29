package com.beancounter.common.model

import com.beancounter.common.utils.BcJson
import jakarta.persistence.AttributeConverter
import tools.jackson.module.kotlin.readValue

/** Keeps what a stored figure leaves out in one text column. */
class LeftOutConverter : AttributeConverter<List<LeftOut>?, String?> {
    override fun convertToDatabaseColumn(leftOut: List<LeftOut>?): String? =
        leftOut?.let(BcJson.objectMapper::writeValueAsString)

    override fun convertToEntityAttribute(json: String?): List<LeftOut>? =
        json?.let { BcJson.objectMapper.readValue<List<LeftOut>>(it) }
}