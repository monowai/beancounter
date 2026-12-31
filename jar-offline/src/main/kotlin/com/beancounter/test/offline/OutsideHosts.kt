package com.beancounter.test.offline

import java.util.concurrent.ConcurrentSkipListSet

/** The outside hosts tests tried to reach. */
object OutsideHosts {
    private val tried = ConcurrentSkipListSet<String>()

    fun note(host: String) {
        tried += host
    }

    /** Those tried since the last call. */
    fun take(): Set<String> = tried.toSet().also(tried::removeAll)
}