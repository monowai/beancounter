package com.beancounter.marketdata.trn.settlement

import io.sentry.spring7.tracing.SentryTransaction
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * Looks for the rates of transactions recorded without them; see [MissingRatesService]. Old ones may never get any,
 * and each asks the rate providers again, so those are tried once a day.
 */
@Service
@ConditionalOnProperty(
    value = ["schedule.enabled"],
    havingValue = "true",
    matchIfMissing = false
)
class MissingRatesSchedule(
    private val missingRatesService: MissingRatesService
) {
    @SentryTransaction(operation = "scheduled", name = "MissingRatesSchedule.fillRecent")
    @Scheduled(
        cron = "\${missing-rates.recent-schedule:0 10 */3 * * *}",
        zone = "#{@scheduleZone}"
    )
    fun fillRecent() {
        missingRatesService.fillRecent()
    }

    @SentryTransaction(operation = "scheduled", name = "MissingRatesSchedule.fill")
    @Scheduled(
        cron = "\${missing-rates.schedule:0 40 4 * * *}",
        zone = "#{@scheduleZone}"
    )
    fun fill() {
        missingRatesService.fill()
    }
}