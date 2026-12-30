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
import com.beancounter.common.model.known
import com.beancounter.common.model.marketValueIn
import com.beancounter.common.utils.MathUtils.Companion.HUNDRED
import com.beancounter.common.utils.bothKnown
import com.beancounter.common.utils.shareOf
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClientException
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Service for calculating sector exposure from portfolio positions.
 *
 * - ETFs: Uses weighted sector allocations from stored exposures
 * - Cash: a group of its own, as on the holdings page
 * - Anything else, a property or a pension included: all of it in the sector it is classified in
 * - Whatever has no sector, and the part of an ETF its weights leave out: "Unclassified"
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
        val totalValue = positions.marketValueIn(valueIn)
        val currency = totals?.currency?.code ?: positions.portfolio.currency.code

        val held = positions.valuesIn(valueIn)
        if (held.isEmpty()) {
            return SectorExposureData(currency = currency)
        }

        val exposures =
            held
                .flatMap { (position, value) ->
                    sectorsOf(position.asset, value).map { (sector, part) -> sector to (position to part) }
                }.groupBy({ (sector, _) -> sector }, { (_, part) -> part })
                .map { (sector, parts) ->
                    val known = parts.known()
                    val value = known.total
                    SectorExposure(
                        sector = sector,
                        marketValue = value?.setScale(2, RoundingMode.HALF_UP),
                        percentage = bothKnown(value, totalValue, ::shareOf),
                        leftOut = known.leftOut
                    )
                }.sortedByDescending { it.marketValue }

        return SectorExposureData(
            exposures = exposures,
            totalValue = totalValue?.setScale(2, RoundingMode.HALF_UP),
            currency = currency,
            leftOut = held.known().leftOut
        )
    }

    /** [value] by sector: an ETF's by its weights, cash as cash, anything else in the one stated for it. */
    private fun sectorsOf(
        asset: Asset,
        value: BigDecimal?
    ): List<Pair<String, BigDecimal?>> =
        when (asset.effectiveReportCategory) {
            AssetCategory.REPORT_ETF -> etfSectors(asset.id, value)
            AssetCategory.REPORT_CASH -> listOf(AssetCategory.REPORT_CASH to value)
            else -> listOf(statedSector(asset.id) to value)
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
        // Rounded or doubled weights can come to more than all of it: they are then shares of what they come to.
        val whole = exposures.sumOf { it.weight }.max(HUNDRED)
        val unclassified = whole.subtract(exposures.sumOf { it.weight })
        return exposures
            .map { it.item.name to it.weight }
            .plus(ClassificationItem.UNCLASSIFIED to unclassified)
            .filter { (_, weight) -> weight.signum() != 0 }
            .map { (sector, weight) ->
                sector to value?.multiply(weight)?.divide(whole, WEIGHTED_VALUE_SCALE, RoundingMode.HALF_UP)
            }
    }

    private fun statedSector(assetId: String): String =
        try {
            marketDataClient
                .getClassifications(assetId)
                .find { it.level == ClassificationLevel.SECTOR }
                ?.item
                ?.name
        } catch (e: RestClientException) {
            log.warn("Failed to fetch classifications for $assetId: ${e.message}")
            null
        } ?: ClassificationItem.UNCLASSIFIED

    companion object {
        private const val WEIGHTED_VALUE_SCALE = 4
    }
}