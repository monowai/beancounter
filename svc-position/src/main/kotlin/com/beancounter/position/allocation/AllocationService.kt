package com.beancounter.position.allocation

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.common.composite.CompositeValuation
import com.beancounter.common.contracts.AllocationData
import com.beancounter.common.contracts.CategoryAllocation
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.heldAssetIds
import com.beancounter.common.model.known
import com.beancounter.common.model.leavesOutDebt
import com.beancounter.common.model.marketValueIn
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.MathUtils.Companion.HUNDRED
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.convertedAt
import com.beancounter.common.utils.shareOf
import com.beancounter.common.utils.sumKnown
import com.beancounter.position.composite.AssetConfigClient
import com.beancounter.position.composite.CpfValuation
import com.beancounter.position.composite.PrivateAssetConfigDto
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Service for calculating asset allocation from portfolio positions.
 * Groups positions by report category and calculates allocation percentages.
 */
@Service
class AllocationService(
    private val tokenService: TokenService,
    private val assetConfigClient: AssetConfigClient
) {
    /**
     * Calculate allocation breakdown from positions.
     *
     * @param positions The valued positions to analyze
     * @param valueIn Which currency context to use (BASE, PORTFOLIO, or TRADE)
     * @return AllocationData with category breakdown and aggregated allocations
     */
    fun calculateAllocation(
        positions: Positions,
        valueIn: Position.In = Position.In.PORTFOLIO
    ): AllocationData {
        if (!positions.hasPositions()) {
            return AllocationData()
        }

        val totals = positions.totals[valueIn]
        val totalValue = positions.marketValueIn(valueIn)
        val currency = totals?.currency?.code ?: positions.portfolio.currency.code

        val values = positions.valuesIn(valueIn)
        val leftOut = values.known().leftOut
        if (values.isEmpty()) {
            return AllocationData(currency = currency)
        }

        val categoryBreakdown =
            values
                .groupBy { (position, _) -> position.asset.effectiveReportCategory }
                .mapValues { (category, held) ->
                    val known = held.known()
                    val value = known.total
                    CategoryAllocation(
                        category = category,
                        marketValue = value?.setScale(2, RoundingMode.HALF_UP),
                        percentage = bothKnown(value, totalValue, ::shareOf),
                        leftOut = known.leftOut
                    )
                }

        // Aggregate into retirement plan categories
        val hasShares = if (totalValue == null) !leftOut.leavesOutDebt() else totalValue.signum() > 0
        val cashAllocation = sumCategoryPercentage(categoryBreakdown, CASH_CATEGORIES).takeIf { hasShares }
        val equityAllocation = sumCategoryPercentage(categoryBreakdown, EQUITY_CATEGORIES).takeIf { hasShares }
        val housingAllocation = sumCategoryPercentage(categoryBreakdown, HOUSING_CATEGORIES).takeIf { hasShares }

        val split = compositeSplit(positions, valueIn)

        return AllocationData(
            cashAllocation = cashAllocation,
            equityAllocation = equityAllocation,
            housingAllocation = housingAllocation,
            totalValue = totalValue?.setScale(2, RoundingMode.HALF_UP),
            currency = currency,
            categoryBreakdown = categoryBreakdown,
            heldAssetIds = positions.heldAssetIds(valueIn),
            compositeLiquid = split.liquid?.setScale(2, RoundingMode.HALF_UP),
            compositeNonLiquid = split.nonLiquid?.setScale(2, RoundingMode.HALF_UP),
            heldWrapperValue = split.wrapper?.setScale(2, RoundingMode.HALF_UP),
            leftOut = leftOut
        )
    }

    /** CPF's liquid and locked shares, and the held tax wrappers' value. */
    private data class CompositeSplit(
        val liquid: BigDecimal?,
        val nonLiquid: BigDecimal?,
        val wrapper: BigDecimal?
    )

    /**
     * Among positions with sub-accounts, in the requested valuation bucket's
     * currency: a CPF position is split into a liquid and non-liquid portion by
     * the sub-account [liquid] flag on
     * [com.beancounter.position.composite.SubAccountDto] — the same flag
     * jar-common's [com.beancounter.common.composite.CompositeValuation] uses,
     * so svc-position and svc-retire stay in lock-step. A held tax wrapper
     * (401(k) / IRA / ISA) is summed at market value, whatever its flags. Any
     * other policy is a plain holding (beancounter #1036).
     *
     * The position's bucket market value is the truth for
     * what the user sees; we apply the liquid/total ratio (derived from
     * the asset config sub-account balances) to that figure. That keeps
     * the FX conversion path identical to the rest of the allocation
     * math — there is no second currency hop.
     */
    private fun compositeSplit(
        positions: Positions,
        valueIn: Position.In
    ): CompositeSplit {
        val liquid = mutableListOf<Pair<Position, BigDecimal?>>()
        val nonLiquid = mutableListOf<Pair<Position, BigDecimal?>>()
        val wrappers = mutableListOf<Pair<Position, BigDecimal?>>()
        for ((position, marketValue) in positions.valuesIn(valueIn)) {
            if (position.subAccounts.isEmpty()) continue
            val config =
                try {
                    assetConfigClient.find(position.asset.id)
                } catch (_: NotFoundException) {
                    // Position has sub-accounts but no config — degrade
                    // gracefully (treat all as liquid via the default
                    // bucket logic upstream).
                    continue
                } catch (ex: BusinessException) {
                    log.warn(
                        "Composite split skipped for {}: {}",
                        position.asset.id,
                        ex.message
                    )
                    continue
                }
            when (config.policyType) {
                in CompositeValuation.wrapperPolicyTypes -> {
                    wrappers += position to marketValue
                }
                CpfValuation.POLICY_TYPE -> {
                    val shares = marketValue?.let { splitMarketValue(config, it) }
                    liquid += position to shares?.first
                    nonLiquid += position to shares?.second
                }
            }
        }
        return CompositeSplit(liquid.known().total, nonLiquid.known().total, wrappers.known().total)
    }

    private fun splitMarketValue(
        config: PrivateAssetConfigDto,
        marketValue: BigDecimal
    ): Pair<BigDecimal, BigDecimal> {
        val total =
            config.subAccounts
                .fold(BigDecimal.ZERO) { acc, sa -> acc.add(sa.balance) }
        if (total.signum() <= 0) return BigDecimal.ZERO to BigDecimal.ZERO
        val liquidBalance =
            config.subAccounts
                .filter { it.liquid }
                .fold(BigDecimal.ZERO) { acc, sa -> acc.add(sa.balance) }
        val liquidShare =
            marketValue
                .multiply(liquidBalance)
                .divide(total, LIQUID_SHARE_SCALE, RoundingMode.HALF_UP)
        val nonLiquidShare = marketValue.subtract(liquidShare)
        return liquidShare to nonLiquidShare
    }

    private fun sumCategoryPercentage(
        breakdown: Map<String, CategoryAllocation>,
        categories: Set<String>
    ): BigDecimal? {
        val held = categories.mapNotNull { breakdown[it] }
        val known = held.mapNotNull { it.percentage }
        // None is held, or of what is held none has a known value.
        return if (known.isEmpty() && held.isNotEmpty()) null else known.sumKnown()?.setScale(2, RoundingMode.HALF_UP)
    }

    /**
     * Convert allocation values to a target currency.
     *
     * @param allocation The source allocation data
     * @param targetCurrency The target currency code (e.g., "NZD")
     * @param fxService The FX service to fetch rates
     * @param rateDate The date for FX rate lookup (defaults to today)
     * @return AllocationData with values converted to target currency; null values without a rate
     */
    fun convertCurrency(
        allocation: AllocationData,
        targetCurrency: String,
        fxService: FxService,
        rateDate: String = DateUtils.TODAY
    ): AllocationData {
        if (allocation.totalValue?.signum() == 0 && allocation.categoryBreakdown.isEmpty()) {
            return allocation.copy(currency = targetCurrency)
        }

        val sourceCurrency = allocation.currency
        val pair = IsoCurrencyPair(from = sourceCurrency, to = targetCurrency)

        val fxRequest = FxRequest(rateDate = rateDate).add(pair)
        val fxResponse = fxService.getRates(fxRequest, tokenService.bearerToken)
        val rate = fxResponse.data.rates[pair]?.rate

        log.debug(
            "Converting allocation from {} to {}: rate={}",
            sourceCurrency,
            targetCurrency,
            rate
        )

        fun converted(value: BigDecimal?): BigDecimal? = (value convertedAt rate)?.setScale(2, RoundingMode.HALF_UP)

        return allocation.copy(
            totalValue = converted(allocation.totalValue),
            currency = targetCurrency,
            // Percentages stay the same; market values convert.
            categoryBreakdown =
                allocation.categoryBreakdown.mapValues { (_, category) ->
                    category.copy(marketValue = converted(category.marketValue))
                },
            // FX-scale the composite-split fields too — otherwise a SGD-
            // labelled response carries USD-magnitude composite values,
            // undercounting the PORTFOLIO bucket by the SGD/USD ratio downstream.
            compositeLiquid = converted(allocation.compositeLiquid),
            compositeNonLiquid = converted(allocation.compositeNonLiquid),
            heldWrapperValue = converted(allocation.heldWrapperValue)
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(AllocationService::class.java)
        private const val LIQUID_SHARE_SCALE = 4

        // Categories that map to Cash allocation
        val CASH_CATEGORIES =
            setOf(
                AssetCategory.REPORT_CASH
            )

        // Categories that map to Equity allocation
        val EQUITY_CATEGORIES =
            setOf(
                AssetCategory.REPORT_EQUITY,
                AssetCategory.REPORT_ETF,
                AssetCategory.REPORT_MUTUAL_FUND
            )

        // Categories that map to Housing/Property allocation
        val HOUSING_CATEGORIES =
            setOf(
                AssetCategory.REPORT_PROPERTY
            )
    }
}