package com.beancounter.position.networth

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.NetWorth
import com.beancounter.common.contracts.NetWorthClassification
import com.beancounter.common.contracts.NetWorthPortfolio
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.DayFlows
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.changePercent
import com.beancounter.common.utils.percentOf
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.composite.AssetConfigClient
import com.beancounter.position.composite.PrivateAssetConfigDto
import com.beancounter.position.valuation.AggregateValuationRequest
import com.beancounter.position.valuation.Valuation
import com.beancounter.position.valuation.gainOnDay
import com.beancounter.position.valuation.runAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Server-side Net Worth headline — the derivation bc-view's
 * useWealthSummary / useNetWorthData used to run in the browser.
 *
 * - holdingsValue: live aggregated positions total, PORTFOLIO view, which the
 *   aggregator already prices in the target currency.
 * - standaloneCompositeValue: non-reserve sub-account balances of composite
 *   configs (CPF / pensions) whose parent asset is NOT held in any selected
 *   portfolio. Held parents already carry the balance via CompositeValuation,
 *   so adding them again would double count.
 * - healthcareReserve: every MA sub-account balance, reported but not added.
 * - FX: one request per call carrying every distinct (source → target) pair;
 *   a missing rate fails fast rather than silently applying 1.0.
 * - weekChange / monthChange / yearChange: see [HoldingsChange].
 * - flowsInOnDay / flowsOutOnDay / flowsOnDay: today's external cash flows, read by
 *   [FlowsOnDay] from the trns the valuation loads and carried on the aggregate.
 */
@Service
class NetWorthService(
    private val valuationService: Valuation,
    private val assetConfigClient: AssetConfigClient,
    private val fxService: FxService,
    private val tokenService: TokenService,
    private val holdingsChange: HoldingsChange
) {
    fun calculate(
        portfolios: Collection<Portfolio>,
        asAt: String,
        currency: String,
        live: Boolean = false
    ): NetWorth {
        val target = currency.trim().uppercase()
        val positions = aggregated(portfolios, asAt, target, live)
        val heldAssetIds =
            positions.positions.values
                .map { it.asset.id }
                .toSet()
        val composite = CompositeTotals.of(assetConfigClient.findAll(), heldAssetIds)

        val sourceCurrencies =
            buildSet {
                positions.totals[Position.In.PORTFOLIO]?.let { add(it.currency.code) }
                portfolios.forEach { add(it.base.code) }
                if (!positions.flowsOnDay.isZero()) add(positions.portfolio.currency.code)
                addAll(composite.standalone.keys)
                addAll(composite.reserve.keys)
            }
        val rates = rates(sourceCurrencies, target, asAt)

        val holdingsTotals = positions.totals[Position.In.PORTFOLIO]
        val holdingsValue =
            if (holdingsTotals == null) {
                BigDecimal.ZERO
            } else {
                holdingsTotals.marketValue?.multiply(rates.getValue(holdingsTotals.currency.code))
            }
        val standaloneCompositeValue = money(convert(composite.standalone, rates))
        val healthcareReserve = money(convert(composite.reserve, rates))
        // Sum the rounded components so totalValue always reconciles with what is returned.
        val totalValue = holdingsValue?.let(::money)?.add(standaloneCompositeValue)
        val gainOnDay = positions.gainOnDay(Position.In.PORTFOLIO)?.let(::money)
        val changes = periodChanges(positions, asAt)
        val weekChangeAmount = changes.week?.let(::money)
        val monthChangeAmount = changes.month?.let(::money)
        val yearChangeAmount = changes.year?.let { money(it.amount) }
        val flows = flowsOnDay(positions, rates)

        return NetWorth(
            asAt = asAt,
            currency = target,
            totalValue = totalValue,
            holdingsValue = holdingsValue?.let(::money),
            standaloneCompositeValue = standaloneCompositeValue,
            healthcareReserve = healthcareReserve,
            gainOnDay = gainOnDay,
            gainOnDayPercent = bothKnown(gainOnDay, totalValue, ::changePercent),
            flowsInOnDay = flows.inflow,
            flowsOutOnDay = flows.outflow,
            flowsOnDay = flows.inflow.add(flows.outflow),
            weekChange = weekChangeAmount,
            weekChangePercent = bothKnown(weekChangeAmount, totalValue, ::changePercent),
            monthChange = monthChangeAmount,
            monthChangePercent = bothKnown(monthChangeAmount, totalValue, ::changePercent),
            yearChange = yearChangeAmount,
            yearChangePercent = bothKnown(yearChangeAmount, totalValue, ::changePercent),
            yearChangeSinceInception = changes.year?.sinceInception ?: false,
            portfolioCount = portfolios.size,
            classificationBreakdown = classificationBreakdown(positions),
            portfolios = portfolioRows(portfolios, rates, totalValue, portfoliosNotValued(positions))
        )
    }

    /**
     * The three period changes, read at once: each is its own blocking price and FX read, so
     * they only overlap on the IO pool, each bound to the caller.
     */
    private fun periodChanges(
        positions: Positions,
        asAt: String
    ): PeriodChanges {
        val caller = SecurityContextHolder.getContext()
        return runBlockingTraced(Dispatchers.IO) {
            val week = async { caller.runAs { holdingsChange.of(positions, asAt, HoldingsChange.WEEK_DAYS) } }
            val month = async { caller.runAs { holdingsChange.of(positions, asAt, HoldingsChange.MONTH_DAYS) } }
            val year = async { caller.runAs { holdingsChange.overYear(positions, asAt) } }
            PeriodChanges(week.await(), month.await(), year.await())
        }
    }

    private class PeriodChanges(
        val week: BigDecimal?,
        val month: BigDecimal?,
        val year: HoldingsChange.YearChange?
    )

    /** The selected portfolios' live aggregated positions in [target]; none without portfolios. */
    private fun aggregated(
        portfolios: Collection<Portfolio>,
        asAt: String,
        target: String,
        live: Boolean
    ): Positions =
        if (portfolios.isEmpty()) {
            Positions()
        } else {
            valuationService
                .getAggregatedPositions(
                    AggregateValuationRequest(
                        portfolios,
                        asAt,
                        value = true,
                        targetCurrencyCode = target,
                        live = live
                    )
                ).data
        }

    /**
     * Composite (CPF / pension) sub-account balances by currency: the healthcare
     * [reserve], reported but never added, and the [standalone] balances of configs
     * whose parent asset no selected portfolio holds.
     */
    private class CompositeTotals(
        val standalone: Map<String, BigDecimal>,
        val reserve: Map<String, BigDecimal>
    ) {
        companion object {
            fun of(
                configs: List<PrivateAssetConfigDto>,
                heldAssetIds: Set<String>
            ): CompositeTotals {
                val standalone = mutableMapOf<String, BigDecimal>()
                val reserve = mutableMapOf<String, BigDecimal>()
                for (config in configs) {
                    if (config.subAccounts.isEmpty()) continue
                    val currency =
                        config.rentalCurrency
                            .orEmpty()
                            .ifBlank { DEFAULT_CONFIG_CURRENCY }
                            .uppercase()
                    val (reserveBalance, nonReserveBalance) =
                        config.subAccounts
                            .filter { it.balance.signum() != 0 }
                            .partition { it.code == HEALTHCARE_RESERVE_CODE }
                            .let { (ma, other) -> sum(ma.map { it.balance }) to sum(other.map { it.balance }) }
                    if (reserveBalance.signum() > 0) {
                        reserve.merge(currency, reserveBalance, BigDecimal::add)
                    }
                    if (nonReserveBalance.signum() > 0 && config.assetId !in heldAssetIds) {
                        standalone.merge(currency, nonReserveBalance, BigDecimal::add)
                    }
                }
                return CompositeTotals(standalone, reserve)
            }
        }
    }

    /**
     * Spot rate from each source currency into [target], keyed by source
     * code. Same-currency entries are 1; a pair svc-data cannot price is an
     * error, never a silent 1.0.
     */
    private fun rates(
        sourceCurrencies: Set<String>,
        target: String,
        asAt: String
    ): Map<String, BigDecimal> {
        val pairs = sourceCurrencies.filter { it != target }.map { IsoCurrencyPair(it, target) }
        if (pairs.isEmpty()) {
            return sourceCurrencies.associateWith { BigDecimal.ONE }
        }
        val fxRequest = FxRequest(rateDate = asAt)
        pairs.forEach { fxRequest.add(it) }
        val fxRates = fxService.getRates(fxRequest, tokenService.bearerToken).data.rates
        return sourceCurrencies.associateWith { source ->
            if (source == target) {
                BigDecimal.ONE
            } else {
                val pair = IsoCurrencyPair(source, target)
                fxRates[pair]?.rate ?: throw BusinessException("No FX rate for $pair as at $asAt")
            }
        }
    }

    /**
     * The day's external cash flows the aggregate carries (see [FlowsOnDay]), in the
     * target currency and rounded to money. The aggregate already reports in the target
     * currency; the rate covers one that does not.
     */
    private fun flowsOnDay(
        positions: Positions,
        rates: Map<String, BigDecimal>
    ): DayFlows {
        val flows = positions.flowsOnDay
        if (flows.isZero()) return DayFlows.NONE
        val converted = flows.times(rates.getValue(positions.portfolio.currency.code))
        return DayFlows(money(converted.inflow), money(converted.outflow))
    }

    private fun convert(
        byCurrency: Map<String, BigDecimal>,
        rates: Map<String, BigDecimal>
    ): BigDecimal =
        byCurrency.entries.fold(BigDecimal.ZERO) { acc, (currency, amount) ->
            acc.add(amount.multiply(rates.getValue(currency)))
        }

    private fun classificationBreakdown(positions: Positions): List<NetWorthClassification> {
        val byGroup =
            positions.positions.values
                .groupBy { liquidityGroup(it.asset.effectiveReportCategory) }
                .mapValues { (_, holdings) ->
                    holdings.mapNotNull { it.moneyValues[Position.In.PORTFOLIO] }.map { it.marketValue }.sumKnown()
                }
        val total = byGroup.values.sumKnown()
        return byGroup.entries
            .sortedByDescending { it.value }
            .map { (group, value) ->
                NetWorthClassification(
                    classification = group,
                    value = value?.let(::money),
                    percentage = bothKnown(value, total, ::percentOf)
                )
            }
    }

    /** The portfolios holding something whose value is not known: what they are worth is not either. */
    private fun portfoliosNotValued(positions: Positions): Set<String> =
        positions.positions.values
            .filter { it.moneyValues[Position.In.PORTFOLIO]?.marketValue == null }
            .flatMap { holding -> holding.portfolioBreakdown.map { it.portfolioId } }
            .toSet()

    private fun portfolioRows(
        portfolios: Collection<Portfolio>,
        rates: Map<String, BigDecimal>,
        totalValue: BigDecimal?,
        notValued: Set<String>
    ): List<NetWorthPortfolio> =
        portfolios.map { portfolio ->
            val rate = rates.getValue(portfolio.base.code)
            val value = portfolio.marketValue.takeUnless { portfolio.id in notValued }?.multiply(rate)
            // Null until the portfolio's first valuation: no change to report.
            val gainOnDay = money((portfolio.gainOnDay ?: BigDecimal.ZERO).multiply(rate))
            NetWorthPortfolio(
                id = portfolio.id,
                code = portfolio.code,
                name = portfolio.name,
                value = value?.let(::money),
                percentage = bothKnown(value, totalValue, ::percentOf),
                irr = portfolio.irr,
                gainOnDay = gainOnDay,
                gainOnDayPercent = bothKnown(gainOnDay, value?.let(::money), ::changePercent)
            )
        }

    private fun money(value: BigDecimal): BigDecimal = value.setScale(MONEY_SCALE, RoundingMode.HALF_UP)

    companion object {
        private const val MONEY_SCALE = 2
        private const val DEFAULT_CONFIG_CURRENCY = "USD"
        private const val HEALTHCARE_RESERVE_CODE = "MA"

        const val GROUP_INVESTMENT = "Investment"
        const val GROUP_CASH = "Cash"
        const val GROUP_PROPERTY = "Property"
        const val GROUP_RETIREMENT = "Retirement"
        const val GROUP_OTHER = "Other"

        /**
         * Liquidity group for a report category. Mirrors bc-view's
         * mapToLiquidityGroup. Keyed only on the [AssetCategory.REPORT_*]
         * constants: svc-data never writes `Asset.reportCategory`, so
         * `effectiveReportCategory` always comes through
         * [AssetCategory.toReportCategory], which normalises every configured
         * category id to one of these constants.
         */
        fun liquidityGroup(category: String): String =
            when (category) {
                AssetCategory.REPORT_EQUITY,
                AssetCategory.REPORT_ETF,
                AssetCategory.REPORT_MUTUAL_FUND,
                AssetCategory.REPORT_INDEX -> GROUP_INVESTMENT
                AssetCategory.REPORT_CASH -> GROUP_CASH
                AssetCategory.REPORT_PROPERTY -> GROUP_PROPERTY
                AssetCategory.REPORT_RETIREMENT_FUND -> GROUP_RETIREMENT
                else -> GROUP_OTHER
            }
    }
}

private fun sum(values: Collection<BigDecimal>): BigDecimal = values.fold(BigDecimal.ZERO, BigDecimal::add)