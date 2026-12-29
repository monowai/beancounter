package com.beancounter.position.networth

import com.beancounter.auth.TokenService
import com.beancounter.client.Assets
import com.beancounter.client.FxService
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.NetWorth
import com.beancounter.common.contracts.NetWorthClassification
import com.beancounter.common.contracts.NetWorthPortfolio
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.DayFlows
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.KnownPart
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.heldAssetIds
import com.beancounter.common.model.knownIn
import com.beancounter.common.model.leavesOutDebt
import com.beancounter.common.model.merged
import com.beancounter.common.telemetry.runBlockingTraced
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.changePercent
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.plusKnown
import com.beancounter.common.utils.shareOf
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
import java.math.MathContext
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
 *   an account whose currency has no rate is left out and named, never counted at 1.0.
 * - weekChange / monthChange / yearChange: see [HoldingsChange].
 * - flowsInOnDay / flowsOutOnDay / flowsOnDay: what crossed the edge of the portfolios today, as
 *   [com.beancounter.position.performance.EdgeCrossings] defines it. A balance stated again today moved an
 *   amount nobody recorded: these and gainOnDay leave it out, and leftOut names it.
 */
@Service
class NetWorthService(
    private val valuationService: Valuation,
    private val assetConfigClient: AssetConfigClient,
    private val fxService: FxService,
    private val tokenService: TokenService,
    private val holdingsChange: HoldingsChange,
    private val assets: Assets
) {
    fun calculate(
        portfolios: Collection<Portfolio>,
        asAt: String,
        currency: String,
        live: Boolean = false
    ): NetWorth {
        val target = currency.trim().uppercase()
        val positions = aggregated(portfolios, asAt, target, live)
        val held = positions.heldAssetIds(Position.In.PORTFOLIO)
        val composite = CompositeTotals.of(assetConfigClient.findAll(), held)

        val rates = rates(positions.currencies(portfolios) + composite.currencies(), target, asAt)

        val holdingsTotals = positions.totals[Position.In.PORTFOLIO] ?: Totals(positions.portfolio.currency)
        val holdingsValue =
            (holdingsTotals.marketValue convertedAt rates[holdingsTotals.currency.code])?.let(::money)
        val standalone =
            KnownPart(composite.standalone, { it.balance convertedAt rates[it.currency] }, ::withoutRate)
        val standaloneCompositeValue = standalone.total?.let(::money)
        val healthcareReserve = convert(composite.reserve, rates)?.let(::money)
        val withoutValue = holdingsTotals.leftOut.filter { it.reason.hidesValue } + standalone.leftOut
        // Sum the rounded components so totalValue always reconciles with what is returned.
        val known =
            listOf(
                holdingsValue.takeIf { held.isNotEmpty() || it?.signum() != 0 },
                standaloneCompositeValue.takeIf { composite.standalone.isNotEmpty() }
            ).filterNotNull()
        val gainOnDayValue =
            holdingsTotals.gainOnDayValue
                .convertedAt(rates[holdingsTotals.currency.code])
                ?.let(::money)
                .withAccounts(
                    standaloneCompositeValue.takeIf { composite.standalone.isNotEmpty() }
                ).takeUnless { withoutValue.leavesOutDebt() }
        val totalValue = known.totalWithout(withoutValue)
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
            holdingsValue = holdingsValue,
            standaloneCompositeValue = standaloneCompositeValue,
            healthcareReserve = healthcareReserve,
            gainOnDay = gainOnDay,
            gainOnDayPercent = bothKnown(gainOnDay, gainOnDayValue, ::changePercent),
            gainOnDayValue = gainOnDayValue,
            flowsInOnDay = flows.inflow,
            flowsOutOnDay = flows.outflow,
            flowsOnDay = flows.inflow plusKnown flows.outflow,
            weekChange = weekChangeAmount,
            weekChangePercent = bothKnown(weekChangeAmount, totalValue, ::changePercent),
            monthChange = monthChangeAmount,
            monthChangePercent = bothKnown(monthChangeAmount, totalValue, ::changePercent),
            yearChange = yearChangeAmount,
            yearChangePercent = bothKnown(yearChangeAmount, totalValue, ::changePercent),
            yearChangeSinceInception = changes.year?.sinceInception ?: false,
            portfolioCount = portfolios.size,
            classificationBreakdown = classificationBreakdown(positions),
            portfolios = portfolios.map { row(it, positions, rates[it.base.code], totalValue) },
            leftOut = (withoutValue + positions.positions.values.withoutChange()).merged()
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
        val standalone: List<StandaloneAccount>,
        val reserve: Map<String, BigDecimal>
    ) {
        fun currencies(): Set<String> = standalone.map { it.currency }.toSet() + reserve.keys

        companion object {
            fun of(
                configs: List<PrivateAssetConfigDto>,
                heldAssetIds: Set<String>
            ): CompositeTotals {
                val standalone = mutableListOf<StandaloneAccount>()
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
                    if (nonReserveBalance.signum() != 0 && config.assetId !in heldAssetIds) {
                        standalone += StandaloneAccount(config.assetId, currency, nonReserveBalance)
                    }
                }
                return CompositeTotals(standalone, reserve)
            }
        }
    }

    /**
     * Spot rate from each source currency into [target], keyed by source
     * code. Same-currency entries are 1; a pair svc-data cannot price is
     * left out, never a silent 1.0.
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
        return sourceCurrencies
            .mapNotNull { source ->
                val rate = if (source == target) BigDecimal.ONE else fxRates[IsoCurrencyPair(source, target)]?.rate
                rate?.let { source to it }
            }.toMap()
    }

    /**
     * The day's external cash flows the aggregate carries (see [Positions.crossings]), in the
     * target currency and rounded to money. The aggregate already reports in the target
     * currency; the rate covers one that does not.
     */
    private fun flowsOnDay(
        positions: Positions,
        rates: Map<String, BigDecimal>
    ): DayFlows {
        val flows = positions.flowsOnDay
        if (flows.isZero()) return DayFlows.NONE
        val converted = flows.convertedAt(rates[positions.portfolio.currency.code])
        return DayFlows(converted.inflow?.let(::money), converted.outflow?.let(::money))
    }

    private fun convert(
        byCurrency: Map<String, BigDecimal>,
        rates: Map<String, BigDecimal>
    ): BigDecimal? = byCurrency.map { (currency, amount) -> amount convertedAt rates[currency] }.sumKnown()

    private fun classificationBreakdown(positions: Positions): List<NetWorthClassification> {
        val byGroup =
            positions.positions.values
                .groupBy { liquidityGroup(it.asset.effectiveReportCategory) }
                .mapValues { (_, holdings) -> holdings.knownIn(Position.In.PORTFOLIO) }
        val isWhole = byGroup.values.none { it.leftOut.leavesOutDebt() }
        val total =
            byGroup.values
                .mapNotNull { it.total }
                .sumKnown()
                .takeIf { isWhole }
        return byGroup.entries
            .sortedByDescending { it.value.total }
            .map { (group, known) ->
                val value = known.total
                NetWorthClassification(
                    classification = group,
                    value = value?.let(::money),
                    percentage = bothKnown(value, total, ::shareOf),
                    leftOut = known.leftOut
                )
            }
    }

    /** [account], whose currency has no rate, as the asset it is kept on. */
    private fun withoutRate(account: StandaloneAccount): LeftOut =
        LeftOut.of(assets.find(account.assetId), LeftOut.Reason.NO_RATE, debt = account.balance.signum() < 0)

    /** [portfolio]'s part of the [positions]; [rate] is from its base currency, for the stored change on day. */
    private fun row(
        portfolio: Portfolio,
        positions: Positions,
        rate: BigDecimal?,
        totalValue: BigDecimal?
    ): NetWorthPortfolio {
        val part = positions.partOf(portfolio)
        // Not the value stored on the portfolio, which is in its base currency: rounded and converted again,
        // the rows would not add up to the total.
        val value = part.total?.let(::money)
        val stored = portfolio.leftOut.orEmpty()
        // Null until the portfolio's first valuation: no change to report. One that counts what is left out now
        // is of another whole.
        val isSameWhole = part.leftOut.all { now -> stored.any { it.reason.hidesValue && it.assetId == now.assetId } }
        val gainOnDay =
            ((portfolio.gainOnDay ?: BigDecimal.ZERO).takeIf { isSameWhole } convertedAt rate)?.let(::money)
        val isWhole = !part.leftOut.leavesOutDebt()
        // The change was stored with the value it was measured on, unless that valuation is an older one.
        val gainOnDayValue =
            ((portfolio.gainOnDayValue convertedAt rate) ?: part.withKnownChange())
                .takeIf { isWhole }
                ?.let(::money)
        return NetWorthPortfolio(
            id = portfolio.id,
            code = portfolio.code,
            name = portfolio.name,
            value = value,
            percentage = bothKnown(value, totalValue, ::shareOf),
            irr = portfolio.irr.takeIf { isWhole },
            gainOnDay = gainOnDay,
            gainOnDayPercent = bothKnown(gainOnDay, gainOnDayValue, ::changePercent),
            gainOnDayValue = gainOnDayValue,
            // What the stored change and return leave out, though the value counts it now, is named for them.
            leftOut =
                (
                    part.leftOut + positions.heldBy(portfolio).withoutChange() +
                        stored.map { it.copy(reason = LeftOut.Reason.NO_COST, debt = false) }
                ).merged()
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

/** The balance of a composite config whose parent asset no selected portfolio holds. */
private class StandaloneAccount(
    val assetId: String,
    val currency: String,
    val balance: BigDecimal
)

/** Holdings whose change on the day is not known, nor what of it was paid in: only their value is counted. */
private fun Iterable<Position>.withoutChange(): List<LeftOut> =
    filter { it.isChangeLeftOut }.map { LeftOut.of(it.asset, LeftOut.Reason.NO_COST) }

private fun Positions.heldBy(portfolio: Portfolio): List<Position> =
    positions.values.filter { holding -> holding.portfolioBreakdown.any { it.portfolioId == portfolio.id } }

/** [portfolio]'s share, by the units it holds, of each holding of these positions. It owes what it owes itself. */
private fun Positions.partOf(portfolio: Portfolio): KnownPart<Pair<Position, BigDecimal?>> =
    KnownPart(
        parts =
            positions.values.flatMap { holding ->
                holding.unitsIn(portfolio).map { holding to holding.valueOf(it) }
            },
        value = { it.second },
        leftOut = { (holding, _) ->
            LeftOut.of(holding).copy(debt = holding.unitsIn(portfolio).sumOf { it }.signum() < 0)
        }
    )

private fun Position.unitsIn(portfolio: Portfolio): List<BigDecimal> =
    portfolioBreakdown.filter { it.portfolioId == portfolio.id }.map { it.quantity }

/** What the parts are worth whose change on the day is known. Null when there are only others. */
private fun KnownPart<Pair<Position, BigDecimal?>>.withKnownChange(): BigDecimal? {
    val changed = counted.filterNot { (holding, _) -> holding.isChangeLeftOut }
    return if (changed.isEmpty()) total.takeIf { counted.isEmpty() } else changed.map { it.second }.sumKnown()
}

/** What [units] of the holding are worth. Portfolios that cancel out hold none together: then by the price. */
private fun Position.valueOf(units: BigDecimal): BigDecimal? {
    val values = getMoneyValues(Position.In.PORTFOLIO)
    val held = quantityValues.getTotal()
    return if (held.signum() == 0) {
        values.priceData.close?.multiply(units)
    } else {
        values.marketValue?.multiply(units)?.divide(held, MathContext.DECIMAL128)
    }
}

private fun Positions.currencies(portfolios: Collection<Portfolio>): Set<String> =
    buildSet {
        totals[Position.In.PORTFOLIO]?.let { add(it.currency.code) }
        portfolios.forEach { add(it.base.code) }
        if (!flowsOnDay.isZero()) add(portfolio.currency.code)
    }

/**
 * What these come to, [leftOut] not in them. Nothing beside what is left out is not a known 0, and what is beside
 * a debt is not what there is.
 */
private fun List<BigDecimal>.totalWithout(leftOut: List<LeftOut>): BigDecimal? =
    if (leftOut.leavesOutDebt() || (isEmpty() && leftOut.isNotEmpty())) null else sumKnown()

/** What the change on the day is measured on: the holdings it counts, and [accounts] kept beside them. */
private fun BigDecimal?.withAccounts(accounts: BigDecimal?): BigDecimal? =
    listOfNotNull(this, accounts).takeIf { it.isNotEmpty() }?.sumKnown()