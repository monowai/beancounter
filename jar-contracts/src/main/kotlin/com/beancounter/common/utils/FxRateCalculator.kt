package com.beancounter.common.utils

import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.utils.bothKnown
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * For the supplied Pairs, compute the cross rates using the supplied rate table data.
 * Returns a rate for every requested CurrencyPair that has one.
 *
 * You should multiply your amount by the rateMap returned by this service.
 */
class FxRateCalculator private constructor() {
    companion object {
        private const val CROSS_RATE_SCALE = 8
        private val dateUtils = DateUtils()

        /**
         * For the supplied Pairs, compute the cross rates using the supplied rate table data.
         * Returns a rate for every requested CurrencyPair that has one. The CurrencyPair serves as the callers
         * index to the result set.
         *
         * @param asAt    Requested date
         * @param currencyPairs   ISO currency codes for which to compute rates, i.e. NZD,AUD
         * @param rateMap Base->Target  (by default, USD->ISO)
         * @return rates for the requested pairs on the requested date, each with the day it is from.
         */
        fun compute(
            asAt: String = DateUtils.TODAY,
            currencyPairs: Collection<IsoCurrencyPair>,
            rateMap: Map<String, FxRate>
        ): FxPairResults {
            val rates =
                currencyPairs
                    .mapNotNull { pair -> calculateRate(pair, rateMap, asAt)?.let { pair to it } }
                    .toMap()
            return FxPairResults(rates)
        }

        /** Null when either side of [pair] has no rate. */
        private fun calculateRate(
            pair: IsoCurrencyPair,
            rateMap: Map<String, FxRate>,
            asAt: String
        ): FxRate? =
            bothKnown(getRate(pair.from, rateMap), getRate(pair.to, rateMap)) { fromRate, toRate ->
                FxRate(
                    fromRate.to,
                    toRate.to,
                    crossRate(pair, fromRate, toRate),
                    dateUtils.getDate(asAt),
                    // The base currency's own rate never changes, so its date is an old one.
                    rateDate = maxOf(fromRate.date, toRate.date)
                )
            }

        private fun crossRate(
            pair: IsoCurrencyPair,
            fromRate: FxRate,
            toRate: FxRate
        ): BigDecimal =
            when {
                pair.from.equals(pair.to, ignoreCase = true) -> BigDecimal.ONE
                pair.from == "USD" -> toRate.rate
                else -> toRate.rate.divide(fromRate.rate, CROSS_RATE_SCALE, RoundingMode.HALF_UP)
            }

        /** A rate of zero is no rate: nothing can be converted at it, nor crossed with it. */
        private fun getRate(
            currency: String,
            rateMap: Map<String, FxRate>
        ): FxRate? = rateMap[currency.uppercase(Locale.getDefault())]?.takeIf { it.rate.signum() > 0 }
    }
}