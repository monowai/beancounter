package com.beancounter.agent.csv

import com.beancounter.agent.vision.withoutCodeFence
import com.beancounter.common.utils.BcJson
import tools.jackson.core.JacksonException

/** The model's reply is not a mapping. */
class UnsuggestedMapping(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Checks a model's mapping reply, as bc-view's `parseMappingReply` does. Columns are padded or
 * cut to the header count; a column it does not know, or names a second time, becomes null; a
 * type value naming no known type is dropped. A reply with no column list or no known date
 * format is not a mapping.
 */
object CsvMappingReply {
    fun parse(
        reply: String,
        headerCount: Int
    ): CsvMapping {
        val raw = read(reply)
        val columns = raw.columns as? List<*> ?: throw UnsuggestedMapping("The reply has no column list")
        val dateFormat =
            DATE_FORMATS.firstOrNull { it == raw.dateFormat }
                ?: throw UnsuggestedMapping("The reply has no known date format")
        val used = mutableSetOf<String>()
        val mapped =
            List(headerCount) { index ->
                columns.getOrNull(index)?.let { it as? String }?.takeIf { it in MAPPABLE_COLUMNS && used.add(it) }
            }
        val types =
            raw.typeValues
                .orEmpty()
                .mapNotNull { (value, type) -> (type as? String)?.takeIf { it in TRN_TYPES }?.let { value to it } }
                .toMap()
        return CsvMapping(mapped, types, dateFormat, raw.market as? String ?: "")
    }

    private fun read(reply: String): Raw =
        try {
            BcJson.objectMapper.readValue(withoutCodeFence(reply), Raw::class.java)
                ?: throw UnsuggestedMapping("The reply is empty")
        } catch (e: JacksonException) {
            throw UnsuggestedMapping("The reply is not a JSON object", e)
        }

    /** The reply as written, each field unchecked. */
    private data class Raw(
        val columns: Any? = null,
        val typeValues: Map<String, Any?>? = null,
        val dateFormat: Any? = null,
        val market: Any? = null
    )
}