package com.beancounter.marketdata.assets.valuation

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.Institution
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.privateasset.PrivateAssetConfigRepository
import com.beancounter.marketdata.currency.CountryOfCurrency
import com.beancounter.marketdata.institution.InstitutionRepository
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.registration.UserPreferencesRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * The assets a user values themselves (bank accounts, private funds and retirement funds
 * that a portfolio of their own holds) and whether each is due to be restated: never valued, or last valued
 * before the owner's stale window. A portfolio only shared with them never counts: restating
 * a managed balance is a deliberate act, made elsewhere. The rule lives here; a client
 * shows the answer and never recomputes it, nor how a value is entered ([ValuationEntry]).
 * The list keeps each institution's assets together, in the owner's stored order and then
 * longest unvalued first, so an asset just valued and not ordered falls to its group's end.
 */
@Service
class ValuationService(
    private val assetRepository: AssetRepository,
    private val institutionRepository: InstitutionRepository,
    private val configRepository: PrivateAssetConfigRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val systemUserService: SystemUserService,
    private val dateUtils: DateUtils
) {
    fun valuations(): Valuations = valuations(systemUserService.getOrThrow())

    /**
     * The caller's private assets that take an institution and name none, held by a
     * portfolio of their own (the rule the valuation list holds by), by name.
     */
    fun missingInstitutions(): MissingInstitutions = missingInstitutions(systemUserService.getOrThrow())

    /**
     * States that the current value of each of [assetIds] still stands today. Every id
     * must be one of the caller's user-valued assets, or nothing is stamped.
     */
    @Transactional
    fun confirm(assetIds: List<String>): Valuations {
        requireConfirmable(assetIds)
        val owner = systemUserService.getOrThrow()
        val ids = assetIds.toSet()
        listed(valuedAssets(owner), ids)
        assetRepository.stampValuedAt(ids, dateUtils.date)
        return valuations(owner)
    }

    /**
     * Stores [assetIds] as the owner's order of one institution's assets, first to last;
     * a repeated id keeps its first place. Every id must be on the caller's valuation list
     * and name the same institution, or nothing is stored. Assets with no institution count
     * as one institution. The institution's listed assets not named lose any stored place,
     * so they come after these.
     */
    @Transactional
    fun order(assetIds: List<String>): Valuations {
        requireConfirmable(assetIds)
        val owner = systemUserService.getOrThrow()
        val valued = valuedAssets(owner)
        val named = assetIds.distinct()
        val institutionIds = listed(valued, named.toSet()).map { it.institutionId }.distinct()
        if (institutionIds.size > 1) {
            throw BusinessException(ONE_INSTITUTION)
        }
        val places = named.withIndex().associate { it.value to it.index }
        val group = valued.filter { it.institutionId == institutionIds.single() }
        group.forEach { it.valuationOrder = places[it.id] }
        assetRepository.saveAll(group)
        return valuations(owner)
    }

    private fun valuations(owner: SystemUser): Valuations {
        val staleDays =
            userPreferencesRepository.findByOwnerId(owner.id).orElse(null)?.valuationStaleDays
                ?: DEFAULT_STALE_DAYS
        val oldestFresh = dateUtils.date.minusDays(staleDays.toLong())
        val institutions = institutionRepository.findVisible(owner.id).associateBy { it.id }
        val listed = byInstitution(valuedAssets(owner))
        val holders = holdingPortfolios(owner, listed)
        val bucketed = bucketedIds(listed)
        val assets =
            listed.map {
                toValuation(it, institutions, oldestFresh, holders[it.id].orEmpty(), it.id in bucketed)
            }
        return Valuations(
            staleDays = staleDays,
            dueCount = assets.count { it.due },
            assets = assets
        )
    }

    private fun missingInstitutions(owner: SystemUser): MissingInstitutions {
        val assets =
            assetRepository
                .findOwnedWithoutInstitution(owner.id, PrivateMarketDataProvider.ID, dateUtils.date)
                .filter { AssetTraits.takesInstitution(it.category, it.marketCode) }
                .map {
                    val identity = identity(it)
                    MissingInstitutionAsset(
                        assetId = it.id,
                        code = identity.code,
                        name = identity.name,
                        category = identity.category,
                        currency = identity.currency,
                        country = identity.country
                    )
                }
        return MissingInstitutions(count = assets.size, assets = assets)
    }

    /**
     * The owner's valuation list, only what a portfolio of their own holds today, in the
     * order the response keeps: longest unvalued first.
     */
    private fun valuedAssets(owner: SystemUser): List<Asset> =
        assetRepository.findOwnedForValuation(
            owner.id,
            PrivateMarketDataProvider.ID,
            VALUED_CATEGORIES,
            dateUtils.date
        )

    /** The owner's own active portfolios holding each listed asset today, ids in order. */
    private fun holdingPortfolios(
        owner: SystemUser,
        listed: List<Asset>
    ): Map<String, List<String>> {
        if (listed.isEmpty()) {
            return emptyMap()
        }
        return assetRepository
            .findOwnHoldingPortfolios(owner.id, listed.map { it.id }, dateUtils.date)
            .groupBy({ it.assetId }, { it.portfolioId })
            .mapValues { it.value.sorted() }
    }

    /**
     * The listed assets whose value is the sum of their buckets (a composite config, CPF):
     * a held one's buckets are set by a BALANCE trn, so no single value is typed for it.
     */
    private fun bucketedIds(listed: List<Asset>): Set<String> {
        if (listed.isEmpty()) {
            return emptySet()
        }
        return configRepository
            .findByAssetIdIn(listed.map { it.id })
            .filter { it.isComposite() }
            .map { it.assetId }
            .toSet()
    }

    private fun toValuation(
        asset: Asset,
        institutions: Map<String, Institution>,
        oldestFresh: LocalDate,
        portfolioIds: List<String>,
        bucketed: Boolean
    ): ValuationAsset {
        val valuedAt = asset.valuedAt
        val identity = identity(asset)
        val institution = asset.institutionId?.let { institutions[it] }
        return ValuationAsset(
            assetId = asset.id,
            code = identity.code,
            name = identity.name,
            category = identity.category,
            currency = identity.currency,
            country = identity.country,
            institutionId = asset.institutionId,
            institutionName = institution?.name,
            institutionCountry = institution?.countryCode,
            valuedAt = valuedAt,
            due = valuedAt == null || valuedAt.isBefore(oldestFresh),
            entry = if (bucketed) ValuationEntry.EDIT else ValuationEntry.VALUE,
            portfolioIds = portfolioIds
        )
    }

    companion object {
        /** The stale window, in days, of an owner who has not chosen one. */
        const val DEFAULT_STALE_DAYS = 30

        /**
         * What a confirm is told when an id is not on the caller's valuation list: another
         * user's asset, or the caller's own that is inactive, unheld or outside the valued set.
         */
        const val NOT_LISTED = "Asset is not on your valuation list"

        /** What an order is told when its assets name more than one institution. */
        const val ONE_INSTITUTION = "Assets to order must share one institution"

        /** The most assets one confirm or order may name. */
        const val MAX_CONFIRM = 500

        // Bank accounts, private funds and retirement funds: the PRIVATE assets whose value the owner states.
        private val VALUED_CATEGORIES = setOf(AssetCategory.ACCOUNT, AssetCategory.MUTUAL_FUND, AssetCategory.POLICY)
    }
}

/** A confirm or an order names at least one asset and no more than [ValuationService.MAX_CONFIRM]. */
private fun requireConfirmable(assetIds: List<String>) {
    if (assetIds.isEmpty()) {
        throw BusinessException("No assets to confirm")
    }
    if (assetIds.size > ValuationService.MAX_CONFIRM) {
        throw BusinessException("At most ${ValuationService.MAX_CONFIRM} assets can be confirmed at once")
    }
}

/**
 * [assets] (longest unvalued first) with each institution's together: institutions in
 * the order of their longest unvalued asset, and within one the owner's stored order
 * first, then the rest as they came.
 */
private fun byInstitution(assets: List<Asset>): List<Asset> =
    assets
        .groupBy { it.institutionId }
        .values
        .flatMap { group -> group.sortedBy { it.valuationOrder ?: Int.MAX_VALUE } }

/** How a client names an owned asset: code, name, category, currency and its country. */
private data class Identity(
    val code: String,
    val name: String,
    val category: String,
    val currency: String,
    val country: String?
)

private fun identity(asset: Asset): Identity {
    // Every asset here is owned, so the owner prefix is known to be there: no length guess.
    val code = AssetTraits.ownedCode(asset.code)
    val currency = asset.accountingType?.currency?.code ?: asset.market.currency.code
    return Identity(
        code = code,
        name = asset.name ?: code,
        category = asset.category.uppercase(),
        currency = currency,
        country = CountryOfCurrency.of(currency)
    )
}

/** The [valued] assets with [ids], or a refusal when any id is not among them. */
private fun listed(
    valued: List<Asset>,
    ids: Set<String>
): List<Asset> {
    val found = valued.filter { it.id in ids }
    if (found.size != ids.size) {
        throw BusinessException(ValuationService.NOT_LISTED)
    }
    return found
}