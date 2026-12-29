package com.beancounter.position.performance.cache

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.utils.BcJson
import jakarta.persistence.AttributeConverter
import tools.jackson.module.kotlin.readValue

/** Keeps the names with a series, so that one served from the cache needs no other read to say what it leaves out. */
class IncomeApartConverter : AttributeConverter<List<IncomeApart>, String> {
    override fun convertToDatabaseColumn(incomeApart: List<IncomeApart>): String =
        BcJson.objectMapper.writeValueAsString(incomeApart)

    override fun convertToEntityAttribute(json: String): List<IncomeApart> = BcJson.objectMapper.readValue(json)
}