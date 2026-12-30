package com.beancounter.position.networth

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.model.Asset
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.knownIn
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.DateUtils
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/**
 * How much the current holdings moved since a past date, read from their
 * closes and FX rates then: one price request and, for foreign holdings, one
 * FX request.
 */
@Component
class HoldingsChange(
    private val priceService: PriceService,
    private val fxService: FxService,
    private val tokenService: TokenService,
    private val dateUtils: DateUtils
) {
    private val cashUtils = CashUtils()

    /**
     * Each priced, non-cash holding's PORTFOLIO value now less that value [days] before: the
     * close then in the asset's own currency, converted at the FX rate then, against today's
     * close in PORTFOLIO terms. The figure carries the period's FX move as well as the price
     * move. A holding with no close then (listed since, or never priced) moves nothing.
     * One without a value now is left out. Null when unknown: [asAt] is not a date, a read failed, or
     * no holding has a price.
     * A secondary figure never fails the headline.
     */
    fun of(
        positions: Positions,
        asAt: String,
        days: Long
    ): BigDecimal? = dateOf(asAt)?.let { changeSince(positions, it.minusDays(days)) }

    /**
     * The [of] figure over 12 months, or from the first transaction in [positions], sold-out
     * ones included, when that is less than 12 months old. Null when unknown.
     */
    fun overYear(
        positions: Positions,
        asAt: String
    ): YearChange? {
        val yearAgo = dateOf(asAt)?.minusYears(1) ?: return null
        val inception =
            positions
                .counted()
                .mapNotNull { it.dateValues.firstTransaction }
                .minOrNull()
                ?.takeIf { it.isAfter(yearAgo) }
        return changeSince(positions, inception ?: yearAgo)?.let { YearChange(it, sinceInception = inception != null) }
    }

    /** What the net worth counts, so that the change is of the same holdings. */
    private fun Positions.counted() = positions.values.knownIn(Position.In.PORTFOLIO).counted

    /** [asAt] as a date; null, logged, when it is not one. */
    private fun dateOf(asAt: String): LocalDate? =
        runCatching { dateUtils.getFormattedDate(asAt) }
            .onFailure { log.warn("Change unknown: asAt {} is not a date: {}", asAt, it.message) }
            .getOrNull()

    private fun changeSince(
        positions: Positions,
        since: LocalDate
    ): BigDecimal? {
        val priced = positions.counted().mapNotNull(::pricedHolding)
        return if (priced.isEmpty()) null else change(priced, since)
    }

    private fun change(
        priced: List<PricedHolding>,
        since: LocalDate
    ): BigDecimal? {
        val closes = closesOn(priced, since) ?: return null
        if (closes.isEmpty()) {
            log.debug("Change unknown: no close for {} holdings at {}", priced.size, since)
            return null
        }
        // What had no close then moves nothing, and what is worth nothing now needs no rate to say so.
        val moved = priced.filter { it.valueNow.signum() != 0 && it.asset.id in closes }
        val rates = ratesOn(moved, since)
        return when (rates) {
            null -> {
                null
            }
            else -> {
                moved.fold(BigDecimal.ZERO) { acc, holding ->
                    val valueThen =
                        holding.valueNow
                            .multiply(closes.getValue(holding.asset.id).multiply(rates.getValue(holding.pair)))
                            .divide(holding.closeNow, RATIO_SCALE, RoundingMode.HALF_UP)
                    acc.add(holding.valueNow.subtract(valueThen))
                }
            }
        }
    }

    /**
     * A non-cash holding's value and close now, both in PORTFOLIO terms; null when unpriced.
     * The trade close is read only to name the currency pair its price is quoted in.
     */
    private fun pricedHolding(position: Position): PricedHolding? {
        if (cashUtils.isCash(position.asset)) return null
        val portfolio = position.moneyValues[Position.In.PORTFOLIO] ?: return null
        val trade = position.moneyValues[Position.In.TRADE] ?: return null
        val closeNow = portfolio.priceData.close?.takeIf { it.signum() > 0 }
        val valueNow = portfolio.marketValue
        if (closeNow == null || valueNow == null || trade.priceData.close == null) return null
        return PricedHolding(
            position.asset,
            IsoCurrencyPair(trade.currency.code, portfolio.currency.code),
            valueNow,
            closeNow,
            position
        )
    }

    /**
     * Rates from each holding's own currency into PORTFOLIO on [since], keyed by pair, the
     * same-currency pair at 1, in one FX request. Null when the rates cannot be read or one
     * is missing: the change is then unknown rather than computed at a made-up rate.
     */
    private fun ratesOn(
        priced: List<PricedHolding>,
        since: LocalDate
    ): Map<IsoCurrencyPair, BigDecimal>? {
        val pairs = priced.map { it.pair }.toSet()
        val foreign = pairs.filter { it.from != it.to }
        val read = if (foreign.isEmpty()) emptyMap() else readRates(foreign, since)
        val missing = read?.let { rates -> foreign.filter { rates[it]?.rate == null } }.orEmpty()
        return when {
            read == null -> {
                null
            }
            missing.isNotEmpty() -> {
                log.warn("Change unknown: no FX rate for {} at {}", missing, since)
                null
            }
            else -> {
                pairs.associateWith { pair -> if (pair.from == pair.to) BigDecimal.ONE else read.getValue(pair).rate }
            }
        }
    }

    /** [pairs] read in one FX request on [since]; null, logged, when the read fails. */
    private fun readRates(
        pairs: List<IsoCurrencyPair>,
        since: LocalDate
    ): Map<IsoCurrencyPair, FxRate>? {
        val request = FxRequest(rateDate = since.toString())
        pairs.forEach { request.add(it) }
        return runCatching { fxService.getRates(request, tokenService.bearerToken).data.rates }
            .onFailure { log.warn("Change unknown: FX for {} unavailable: {}", since, it.message) }
            .getOrNull()
    }

    /** Positive closes by asset id on [since]; null when the prices cannot be read. */
    private fun closesOn(
        priced: List<PricedHolding>,
        since: LocalDate
    ): Map<String, BigDecimal>? {
        val request =
            PriceRequest(
                date = since.toString(),
                assets = priced.map { PriceAsset(it.asset.market.code, it.asset.code, assetId = it.asset.id) },
                currentMode = false,
                splits = PriceRequest.splitsOf(priced.map { it.position })
            )
        return try {
            priceService
                .getPrices(request, tokenService.bearerToken)
                .data
                .filter { it.close.signum() > 0 }
                .associate { it.asset.id to it.close }
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: RuntimeException
        ) {
            log.warn("Change unknown: prices for {} unavailable: {}", since, e.message)
            null
        }
    }

    /** [amount] moved over 12 months, or from the first transaction when [sinceInception]. */
    data class YearChange(
        val amount: BigDecimal,
        val sinceInception: Boolean
    )

    private class PricedHolding(
        val asset: Asset,
        val pair: IsoCurrencyPair,
        val valueNow: BigDecimal,
        val closeNow: BigDecimal,
        val position: Position
    )

    companion object {
        private const val RATIO_SCALE = 8
        const val WEEK_DAYS = 7L
        const val MONTH_DAYS = 30L
        private val log = LoggerFactory.getLogger(HoldingsChange::class.java)
    }
}