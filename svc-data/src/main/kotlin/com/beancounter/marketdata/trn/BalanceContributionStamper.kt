package com.beancounter.marketdata.trn

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.MathUtils.Companion.MONTHS_PER_YEAR
import com.beancounter.marketdata.assets.privateasset.ContributionFrequency
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfig
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfigRepository
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.temporal.ChronoUnit

/**
 * Read-time enrichment for BALANCE snapshots of contribution-driven private
 * assets (CPF, pensions).
 *
 * Stamps each non-first snapshot with the contribution planned since the prior
 * snapshot, derived from the asset's [PrivateAssetConfig.monthlyContribution].
 *
 * The value is an ESTIMATE (the configured contribution, not recorded actuals):
 * svc-position counts only recorded money as paid in and reads none of it. It
 * is never persisted — [Trn.contribution] is `@Transient`.
 */
@Component
class BalanceContributionStamper(
    private val privateAssetConfigRepository: PrivateAssetConfigRepository
) {
    fun stamp(trns: Collection<Trn>) {
        val balances = trns.filter { it.trnType == TrnType.BALANCE }
        if (balances.isEmpty()) return

        val configByAsset =
            privateAssetConfigRepository
                .findByAssetIdIn(balances.map { it.asset.id }.distinct())
                .associateBy { it.assetId }

        // Each (portfolio, asset) is an independent snapshot series.
        balances
            .groupBy { it.portfolio.id to it.asset.id }
            .forEach { (key, series) ->
                val monthly = monthlyEquivalent(configByAsset[key.second]) ?: return@forEach
                val ordered = series.sortedWith(compareBy({ it.tradeDate }, { it.createdAt }))
                // First snapshot is the starting principal: nothing was planned before it.
                for (i in 1 until ordered.size) {
                    val months =
                        ChronoUnit.MONTHS
                            .between(
                                ordered[i - 1].tradeDate.withDayOfMonth(1),
                                ordered[i].tradeDate.withDayOfMonth(1)
                            ).coerceAtLeast(0)
                    if (months > 0) {
                        ordered[i].contribution = monthly.multiply(BigDecimal(months))
                    }
                }
            }
    }

    /** Monthly-equivalent contribution, or null when none is configured. */
    private fun monthlyEquivalent(config: PrivateAssetConfig?): BigDecimal? {
        val amount = config?.monthlyContribution ?: return null
        if (amount.signum() <= 0) return null
        return if (config.contributionFrequency == ContributionFrequency.ANNUAL) {
            amount.divide(MONTHS_PER_YEAR, MONTHLY_AMOUNT_SCALE, RoundingMode.HALF_UP)
        } else {
            amount
        }
    }

    companion object {
        private const val MONTHLY_AMOUNT_SCALE = 4
    }
}