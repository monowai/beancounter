package com.beancounter.marketdata.trn.settlement

import io.sentry.spring7.tracing.SentryTransaction
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/** Looks for the rates of transactions recorded without them; see [MissingRatesService]. */
@Service
@ConditionalOnProperty(
    value = ["schedule.enabled"],
    havingValue = "true",
    matchIfMissing = false
)
class MissingRatesSchedule(
    private val missingRatesService: MissingRatesService
) {
    @SentryTransaction(operation = "scheduled", name = "MissingRatesSchedule.fill")
    @Scheduled(
        cron = "\${missing-rates.schedule:0 10 */3 * * *}",
        zone = "#{@scheduleZone}"
    )
    fun fill() {
        missingRatesService.fill()
    }
}