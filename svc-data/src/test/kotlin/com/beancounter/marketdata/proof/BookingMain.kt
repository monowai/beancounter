package com.beancounter.marketdata.proof

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import com.beancounter.common.utils.BcJson
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * Reads one history of several portfolios per line on stdin and writes it back with what bc-data
 * serves for it in `served`, or why bc-data refused it in `refused`.
 */
fun main() {
    (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).level = Level.OFF
    val mapper = BcJson.objectMapper
    val engine = BookingEngine()
    val out = System.out.bufferedWriter()
    generateSequence(::readlnOrNull).forEach { line ->
        val history = mapper.readTree(line) as ObjectNode
        @Suppress("TooGenericExceptionCaught")
        try {
            history.set("served", mapper.valueToTree<JsonNode>(engine.book(history)))
        } catch (e: Exception) {
            history.put("refused", "${e.javaClass.simpleName}: ${e.message}")
        }
        out.write(mapper.writeValueAsString(history))
        out.newLine()
        out.flush()
    }
}