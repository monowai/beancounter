package com.beancounter.marketdata.trn.settlement

import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.trn.TrnChangeEffects
import com.beancounter.marketdata.trn.TrnRepository
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Gives settled transactions the rates they were recorded without. Someone in a time zone ahead records a trade on
 * their own date, which has no rate here yet: until it has, its amounts in other currencies are not known.
 */
@Service
@Transactional
class MissingRatesService(
    private val trnRepository: TrnRepository,
    private val fxTransactions: FxTransactions,
    private val trnChangeEffects: TrnChangeEffects,
    private val dateUtils: DateUtils
) {
    /** The transactions of the last days, whose rates can still come in. */
    fun fillRecent(): Int = fill(dateUtils.date.minusDays(DateUtils.MAX_CARRIED_DAYS))

    /**
     * Looks at the transactions [from] a day on, or at all of them. Returns how many got their rates. One that has
     * none yet stays as it is, for the next run.
     */
    fun fill(from: LocalDate = LocalDate.EPOCH): Int {
        val unanswered = mutableSetOf<List<Any>>()
        val rated =
            trnRepository
                .findWithoutRates(TrnStatus.SETTLED, TrnType.SPLIT, from, dateUtils.date)
                .mapNotNull { trn ->
                    // A provider that had none for a day is not asked for the same ones again in this run.
                    val wanted = trn.ratesWanted()
                    if (wanted in unanswered) null else rated(trn) ?: null.also { unanswered.add(wanted) }
                }
        rated
            .groupBy { it.trn.portfolio.id }
            .forEach { (portfolioId, changes) ->
                trnChangeEffects.invalidate(portfolioId, changes.map { it.trn }, changes.flatMap { it.cashLegs })
            }
        if (rated.isNotEmpty()) log.info("Rates found for {} transactions", rated.size)
        return rated.size
    }

    private fun rated(trn: Trn): Rated? {
        val before = trn.copy()
        try {
            fxTransactions.setRates(trn.portfolio, trn)
        } catch (
            // FX providers throw a range of runtime errors: any of them means that there is no rate yet.
            @Suppress("TooGenericExceptionCaught")
            ex: RuntimeException
        ) {
            log.warn("No rates yet for {} on {}: {}", trn.id, trn.tradeDate, ex.message)
            return null
        }
        val isCashFound = trn.deriveCashAmount()
        trnRepository.save(trn)
        return Rated(trn, if (isCashFound) trnChangeEffects.syncCash(trn, before).cashLegs else emptyList())
    }

    /** What decides which rates are asked for: the day, the currencies, and those it has already. */
    private fun Trn.ratesWanted(): List<Any> =
        listOf(
            tradeDate,
            listOf(tradeCurrency, cashCurrency, portfolio.currency, portfolio.base).map { it?.code },
            listOf(tradePortfolioRate, tradeBaseRate, tradeCashRate).map { it.signum() == 0 }
        )

    private class Rated(
        val trn: Trn,
        val cashLegs: Collection<Trn>
    )

    private companion object {
        val log = LoggerFactory.getLogger(MissingRatesService::class.java)
    }
}