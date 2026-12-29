package com.beancounter.position.performance.cache

import com.beancounter.common.utils.BcJson
import com.beancounter.position.performance.ChartedAsset
import jakarta.persistence.AttributeConverter
import tools.jackson.module.kotlin.readValue

/** Keeps the names with a series, so that one served from the cache needs no other read to say what it leaves out. */
class ChartedAssetConverter : AttributeConverter<List<ChartedAsset>, String> {
    override fun convertToDatabaseColumn(assets: List<ChartedAsset>): String =
        BcJson.objectMapper.writeValueAsString(assets)

    override fun convertToEntityAttribute(json: String): List<ChartedAsset> = BcJson.objectMapper.readValue(json)
}