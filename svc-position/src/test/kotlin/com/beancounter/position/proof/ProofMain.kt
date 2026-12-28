package com.beancounter.position.proof

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper

/** Reads one history per line on stdin and writes the first engine's figures per line on stdout. */
fun main() {
    (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).level = Level.OFF
    val mapper = JsonMapper.builder().build()
    val engine = FirstEngine()
    val out = System.out.bufferedWriter()
    var line = readlnOrNull()
    while (line != null) {
        val history = mapper.readTree(line)
        val result =
            @Suppress("TooGenericExceptionCaught")
            try {
                engine.value(history)
            } catch (e: Exception) {
                mapOf("id" to history["id"].asString(), "error" to "${e.javaClass.simpleName}: ${e.message}")
            }
        out.write(mapper.writeValueAsString(result))
        out.newLine()
        out.flush()
        line = readlnOrNull()
    }
}
