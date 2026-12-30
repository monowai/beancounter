package com.beancounter.position.proof

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import com.beancounter.common.utils.BcJson
import org.slf4j.LoggerFactory

/** Reads one booked history of several portfolios per line on stdin and writes svc-position's responses per line on stdout. */
fun main() {
    (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).level = Level.OFF
    val mapper = BcJson.objectMapper
    val engine = PortfoliosEngine()
    val out = System.out.bufferedWriter()
    generateSequence(::readlnOrNull).forEach { line ->
        val history = mapper.readTree(line)
        val refused = history["refused"]
        val answer =
            if (refused == null) {
                engine.value(history)
            } else {
                mapOf("id" to history["id"].asString(), "error" to refused.asString())
            }
        out.write(mapper.writeValueAsString(answer))
        out.newLine()
        out.flush()
    }
}