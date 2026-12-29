package com.beancounter.agent.reads

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Deletes kept reads older than `agent.reads.retention-hours`. Their outcomes carry merchants, amounts
 * and the number of a bank account; they are not kept. Scheduling is enabled by the conversation purge.
 */
@Component
class KeptReadRetention(
    private val reads: KeptReads,
    @Value($$"${agent.reads.retention-hours:24}") private val retentionHours: Long
) {
    private val log = LoggerFactory.getLogger(KeptReadRetention::class.java)

    @Scheduled(cron = $$"${agent.reads.purge-cron:0 0 * * * *}")
    fun purge() {
        val purged = reads.purgeOlderThan(Duration.ofHours(retentionHours))
        log.info("Purged {} kept reads older than {} hours", purged, retentionHours)
    }
}