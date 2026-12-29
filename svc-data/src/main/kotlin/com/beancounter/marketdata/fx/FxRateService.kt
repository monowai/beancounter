package com.beancounter.marketdata.fx

import com.beancounter.client.FxService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.exception.SystemException
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.FxRateCalculator
import com.beancounter.common.utils.PreviousClosePriceDate
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import com.beancounter.marketdata.currency.CurrencyService
import com.beancounter.marketdata.fx.fxrates.FxProviderService
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.persistence.ConflictTolerantWriter
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Server side implementation to obtain FXRates from a source that can be
 * used to multiply by an amount to obtain the value in another currency.
 */
@Service
class FxRateService(
    private val fxProviderService: FxProviderService,
    private val currencyService: CurrencyService,
    private val marketService: MarketService,
    val marketUtils: PreviousClosePriceDate = PreviousClosePriceDate(DateUtils()),
    val fxRateRepository: FxRateRepository,
    private val conflictTolerantWriter: ConflictTolerantWriter
) : FxService {
    private val log = LoggerFactory.getLogger(FxRateService::class.java)
    private val dateUtils = DateUtils()
    private var cacheInvalidationProducer: CacheInvalidationProducer? = null

    @Autowired(required = false)
    fun setCacheInvalidationProducer(producer: CacheInvalidationProducer?) {
        this.cacheInvalidationProducer = producer
    }

    /**
     * Get base currency rate (e.g., USD->USD = 1.0).
     * When provider is null, returns any cached base rate.
     * When provider is specified, returns that provider's base rate.
     */
    private fun baseCurrencyFxRate(provider: String?): FxRate {
        val baseCurrency = currencyService.currencyConfig.baseCurrency
        val existingRate =
            if (provider != null) {
                fxRateRepository.findBaseRateByProvider(baseCurrency, provider)
            } else {
                fxRateRepository.findBaseRate(baseCurrency)
            }
        if (existingRate == null) {
            // Create base rate with the effective provider (default if null)
            val effectiveProvider = provider ?: fxProviderService.getDefaultProviderId()
            val usdToUsdRate =
                FxRate(
                    from = baseCurrency,
                    rate = BigDecimal.ONE,
                    date = dateUtils.getDate("1900-01-01"),
                    provider = effectiveProvider
                )
            fxRateRepository.save(usdToUsdRate)
            return usdToUsdRate
        }
        return existingRate
    }

    @Transactional
    override fun getRates(
        fxRequest: FxRequest,
        token: String
    ): FxResponse {
        for ((from, to) in fxRequest.pairs) {
            currencyService.getCode(from)
            currencyService.getCode(to)
        }

        val rates = resolveRates(fxRequest.rateDate, fxRequest.provider)
        val mappedRates = rates.associateBy { it.to.code }.toMutableMap()
        return FxResponse(
            FxRateCalculator.compute(
                fxRequest.rateDate,
                fxRequest.pairs,
                mappedRates
            )
        )
    }

    /**
     * The stored USD->X rates for [rateDate], fetching and caching them from the provider when the
     * date has none, else falling back to the most recent cached date. Comparison mode (an
     * explicit [provider]) reads only that provider's rates. Whichever they come from, only those
     * [usableOn] the date are given, so a currency can be without one.
     */
    private fun resolveRates(
        rateDate: String,
        provider: String?
    ): MutableList<FxRate> {
        val dateToFind = getDate(rateDate)
        val isComparisonMode = provider != null

        // For normal valuations (no explicit provider): use any cached rate regardless of provider
        // For comparison mode (explicit provider): use provider-specific cache
        var rates =
            if (isComparisonMode) {
                fxRateRepository.findByDateRangeAndProvider(dateToFind, provider)
            } else {
                fxRateRepository.findByDateRange(dateToFind)
            }

        // Check if we have actual rates for the requested date (not just base rates from 1900)
        val hasRatesForDate = rates.any { it.date == dateToFind }
        if (!hasRatesForDate) {
            // No cached rates found for this date - fetch from external API
            val effectiveProvider = provider ?: fxProviderService.getDefaultProviderId()
            val dateString = dateToFind.toString()
            log.info(
                "Retrieving FX rates from {} for {} (requested={}, comparison={})",
                effectiveProvider,
                dateString,
                rateDate,
                isComparisonMode
            )
            rates = fxProviderService.getRates(dateString, provider).toMutableList()
            if (rates.isNotEmpty()) {
                // A concurrent request for the same date can race this insert (both see
                // no cached rate, both fetch from the provider, both try to write the
                // same deterministic FxRate.id). The writer isolates the attempt in its
                // own transaction and skips only the rows a concurrent winner already
                // committed - the in-memory `rates` below are the same values either way.
                conflictTolerantWriter.saveAll(fxRateRepository, rates)
                cacheInvalidationProducer?.sendFxEvent(dateToFind)
            }
        }
        val (base, others) = rates.usableOn(dateToFind).partition { it.isOfBase }
        return others
            .ifEmpty { mostRecentBefore(dateToFind) }
            .plus(base.ifEmpty { listOf(baseCurrencyFxRate(provider)) })
            .toMutableList()
    }

    /** What was stored last before [date], for when no provider has any. */
    private fun mostRecentBefore(date: LocalDate): List<FxRate> {
        val rates = fxRateRepository.findMostRecentBefore(date).usableOn(date).filterNot { it.isOfBase }
        if (rates.isEmpty()) {
            log.warn("No rates for {}", date)
        } else {
            log.warn("Using cached rates from {} for {} (providers unavailable)", rates.first().date, date)
        }
        return rates
    }

    /**
     * One triangulated rate, [from] -> [to], dated by the rates it was computed from — on a
     * fallback, the earlier cached date rather than the date requested. Prices a currency pair
     * asset with the same rates a valuation converts with.
     */
    @Transactional
    fun getPairRate(
        from: String,
        to: String,
        rateDate: String = DateUtils.TODAY
    ): FxRate {
        val pair = IsoCurrencyPair(currencyService.getCode(from).code, currencyService.getCode(to).code)
        val rates = resolveRates(rateDate, null)
        // Base rates sit at 1900-01-01, so the latest date is the one the real rates are for.
        val ratesOn = rates.maxOf { it.date }
        return FxRateCalculator
            .compute(ratesOn.toString(), listOf(pair), rates.associateBy { it.to.code })
            .rates[pair] ?: throw SystemException("No rates found for $pair on $rateDate")
    }

    /**
     * Get FX rates for multiple dates in a single call (DB-only, no provider calls).
     * Only dates that already have cached rates are returned; dates with no prior
     * cached data are skipped entirely. When a date within the range has no exact
     * match, the most recent prior cached date provides the fallback when it is [usableOn] that
     * date, and each rate says which date it is from in [FxRate.rateDate].
     */
    @Transactional
    fun getBulkRates(request: BulkFxRequest): BulkFxResponse {
        if (request.pairs.isEmpty()) return BulkFxResponse()

        val requestedDates = request.dates.map(dateUtils::getDate)
        val (windowStart, windowEnd) =
            if (requestedDates.isNotEmpty()) {
                // Narrow window: minimum cluster of dates the caller actually needs,
                // plus a small lookback so nearest-prior fallback (weekends, holidays)
                // can resolve. Avoids the 10y all-rates load that OOM'd bc-data on the
                // wealth-performance "ALL" chart (DATA-45, 2026-05-18).
                val minDate = requestedDates.min().minusDays(MAX_RATE_AGE_DAYS)
                val maxDate = requestedDates.max()
                minDate to maxDate
            } else {
                // Back-compat path for callers that still send only startDate/endDate.
                dateUtils.getDate(request.startDate) to dateUtils.getDate(request.endDate)
            }

        val allRates = fxRateRepository.findByDateBetween(windowStart, windowEnd)

        // Also fetch the base currency rate (USD->USD = 1.0)
        val baseCurrency = currencyService.currencyConfig.baseCurrency
        val baseRate = fxRateRepository.findBaseRate(baseCurrency)

        // Group rates by date
        val ratesByDate = allRates.groupBy { it.date }

        // Iterate exactly the dates the caller cares about when supplied; otherwise
        // fall back to the cached-dates-in-range behaviour for legacy callers.
        val datesToResolve =
            if (requestedDates.isNotEmpty()) {
                requestedDates.sorted()
            } else {
                collectUniqueDates(windowStart, windowEnd, ratesByDate.keys)
            }

        val result = mutableMapOf<String, FxPairResults>()
        val storedDates = ratesByDate.keys.sorted()

        for (date in datesToResolve) {
            // Exact date, else the nearest stored date on or before it inside the loaded window
            val sourceDate = storedDates.lastOrNull { !it.isAfter(date) } ?: continue
            val usable = ratesByDate.getValue(sourceDate).usableOn(date)
            val mappedRates = usable.associateBy { it.to.code }.toMutableMap()
            if (baseRate != null) mappedRates.putIfAbsent(baseCurrency.code, baseRate)

            val rates = FxRateCalculator.compute(date.toString(), request.pairs, mappedRates).rates
            val missing = request.pairs - rates.keys
            if (missing.isNotEmpty()) {
                log.warn("Missing FX rate data for {} on {}", missing, date)
            }
            if (rates.isNotEmpty()) {
                result[date.toString()] = FxPairResults(rates)
            }
        }

        return BulkFxResponse(result)
    }

    private fun collectUniqueDates(
        startDate: LocalDate,
        endDate: LocalDate,
        cachedDates: Set<LocalDate>
    ): List<LocalDate> {
        // Return all dates from the cached set within range, sorted
        return cachedDates
            .filter { !it.isBefore(startDate) && !it.isAfter(endDate) }
            .sorted()
    }

    /**
     * Get available FX provider IDs.
     */
    fun getAvailableProviders(): List<String> = fxProviderService.getAvailableProviders()

    fun getDate(date: String) =
        marketUtils.getPriceDate(
            dateUtils.offsetNow(date).toZonedDateTime(),
            marketService.getMarket("US"),
            dateUtils.isToday(date)
        )
}

/**
 * The longest that a rate stands for the days after its own: it covers any run of weekends and bank holidays
 * in developed markets.
 */
private const val MAX_RATE_AGE_DAYS = 10L

/**
 * Those of these rates that are of [date], or near enough before it. An older one is no rate at all: a missing
 * rate is never replaced by another. The base currency's rate to itself has no age: it is always 1.
 */
private fun List<FxRate>.usableOn(date: LocalDate): List<FxRate> =
    filter { it.isOfBase || it.date >= date.minusDays(MAX_RATE_AGE_DAYS) }

private val FxRate.isOfBase get() = from.code == to.code