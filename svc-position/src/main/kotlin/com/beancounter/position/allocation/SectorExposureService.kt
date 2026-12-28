package com.beancounter.position.allocation

import com.beancounter.client.services.MarketDataClient
import com.beancounter.common.contracts.SectorExposure
import com.beancounter.common.contracts.SectorExposureData
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.ClassificationItem
import com.beancounter.common.model.ClassificationLevel
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.utils.MathUtils.Companion.HUNDRED
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.shareOf
import com.beancounter.common.utils.sumKnown
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClientException
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Service for calculating sector exposure from portfolio positions.
 *
 * - ETFs: Uses weighted sector allocations from stored exposures
 * - Equities: Uses 100% allocation to classified sector
 * - Other: Groups by report category as "Unclassified"
 */
@Service
class SectorExposureService(
    private val marketDataClient: MarketDataClient
) {
    private val log = LoggerFactory.getLogger(SectorExposureService::class.java)

    /**
     * Calculate sector exposure from positions.
     *
     * @param positions The valued positions to analyze
     * @param valueIn Which currency context to use (BASE, PORTFOLIO, or TRADE)
     * @return SectorExposureData with sector breakdown
     */
    fun calculateSectorExposure(
        positions: Positions,
        valueIn: Position.In = Position.In.PORTFOLIO
    ): SectorExposureData {
        if (!positions.hasPositions()) {
            return SectorExposureData()
        }

        val totals = positions.totals[valueIn]
        val totalValue = if (totals == null) BigDecimal.ZERO else totals.marketValue
        val currency = totals?.currency?.code ?: positions.portfolio.currency.code

        val held = positions.valuesIn(valueIn)
        if (held.isEmpty()) {
            return SectorExposureData(currency = currency)
        }

        val exposures =
            held
                .flatMap { (position, value) -> sectorsOf(position.asset, value) }
                .groupBy({ (sector, _) -> sector }, { (_, value) -> value })
                .map { (sector, values) ->
                    val value = values.sumKnown()
                    SectorExposure(
                        sector = sector,
                        marketValue = value?.setScale(2, RoundingMode.HALF_UP),
                        percentage = bothKnown(value, totalValue, ::shareOf)
                    )
                }.sortedByDescending { it.marketValue }

        return SectorExposureData(
            exposures = exposures,
            totalValue = totalValue?.setScale(2, RoundingMode.HALF_UP),
            currency = currency
        )
    }

    /** [value] by sector: an ETF's by its weights, an equity's in its own, anything else's in its category. */
    private fun sectorsOf(
        asset: Asset,
        value: BigDecimal?
    ): List<Pair<String, BigDecimal?>> =
        when (val category = asset.effectiveReportCategory) {
            AssetCategory.REPORT_ETF -> etfSectors(asset.id, value)
            AssetCategory.REPORT_EQUITY -> listOf(equitySector(asset.id) to value)
            else -> listOf(category to value)
        }

    private fun etfSectors(
        assetId: String,
        value: BigDecimal?
    ): List<Pair<String, BigDecimal?>> {
        val exposures =
            try {
                marketDataClient.getExposures(assetId)
            } catch (e: RestClientException) {
                log.warn("Failed to fetch exposures for ETF $assetId: ${e.message}")
                emptyList()
            }
        if (exposures.isEmpty()) return listOf(ClassificationItem.UNCLASSIFIED to value)
        return exposures.map {
            it.item.name to value?.multiply(it.weight)?.divide(HUNDRED, WEIGHTED_VALUE_SCALE, RoundingMode.HALF_UP)
        }
    }

    private fun equitySector(assetId: String): String =
        try {
            marketDataClient
                .getClassifications(assetId)
                .find { it.level == ClassificationLevel.SECTOR }
                ?.item
                ?.name
        } catch (e: RestClientException) {
            log.warn("Failed to fetch classifications for Equity $assetId: ${e.message}")
            null
        } ?: ClassificationItem.UNCLASSIFIED

    companion object {
        private const val WEIGHTED_VALUE_SCALE = 4
    }
}