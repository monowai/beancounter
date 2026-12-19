package com.beancounter.marketdata.assets

import com.beancounter.common.model.Asset
import com.beancounter.marketdata.portfolio.TRN_HOLDS_ASSET
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.Optional
import java.util.stream.Stream

/**
 * The one rule for "an owner's active asset on `:marketCode` that an active portfolio of the
 * owner's own (`:ownerId`) holds on `:heldOn`", as a JPQL predicate over an asset `a`. A
 * portfolio only shared with the owner does not count. See [TRN_HOLDS_ASSET].
 */
const val OWNED_HELD_ASSET: String =
    "a.systemUser.id = :ownerId " +
        "AND a.status = com.beancounter.common.model.Status.Active " +
        "AND a.marketCode = :marketCode " +
        "AND EXISTS (SELECT 1 FROM Trn t LEFT JOIN t.cashAsset c WHERE " + TRN_HOLDS_ASSET +
        " AND t.portfolio.owner.id = :ownerId) "

/**
 * CRUD interface for Asset details.
 */
interface AssetRepository : JpaRepository<Asset, String> {
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.marketCode = :marketCode"
    )
    fun findByMarketCode(
        @Param("marketCode") marketCode: String
    ): List<Asset>

    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.marketCode = :marketCode AND a.code = :code"
    )
    fun findByMarketCodeAndCode(
        @Param("marketCode") marketCode: String,
        @Param("code") code: String
    ): Optional<Asset>

    /**
     * Every asset with [code] on a market other than the [excluded] ones. A user-owned asset is
     * never a listing: it belongs to its owner, whatever market it names.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.accountingType " +
            "WHERE a.code = :code AND a.marketCode NOT IN :excluded AND a.systemUser IS NULL"
    )
    fun findByCodeOutside(
        @Param("code") code: String,
        @Param("excluded") excluded: Collection<String>
    ): List<Asset>

    /**
     * Find all active assets with non-empty codes for price refresh.
     * Excludes:
     * - Inactive assets (delisted, etc.)
     * - Assets with empty codes (data quality issues)
     * - Private market assets (user-defined assets without external pricing)
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND a.marketCode <> 'PRIVATE'"
    )
    fun findActiveAssetsForPricing(): Stream<Asset>

    /**
     * Find active assets with at least one positive net holding across all
     * transactions. Used by the scheduled price refresh to skip orphans —
     * assets sold-out, never bought, or never traded. Refreshing those wastes
     * provider quota and floods Sentry with provider errors (DATA-2H, DATA-3A)
     * for tickers no user holds anymore.
     *
     * Net position = SUM(BUY/ADD) - SUM(SELL/REDUCE). SPLIT/DIVI/cash flows
     * are excluded — they don't change quantity in the same way.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND a.marketCode <> 'PRIVATE' " +
            "AND EXISTS (" +
            "  SELECT 1 FROM Trn t WHERE t.asset = a " +
            "  GROUP BY t.asset " +
            "  HAVING SUM(" +
            "    CASE " +
            "      WHEN t.trnType IN (" +
            "        com.beancounter.common.model.TrnType.BUY, " +
            "        com.beancounter.common.model.TrnType.ADD" +
            "      ) THEN t.quantity " +
            "      WHEN t.trnType IN (" +
            "        com.beancounter.common.model.TrnType.SELL, " +
            "        com.beancounter.common.model.TrnType.REDUCE" +
            "      ) THEN -t.quantity " +
            "      ELSE 0 " +
            "    END" +
            "  ) > 0" +
            ")"
    )
    fun findHeldAssetsForPricing(): Stream<Asset>

    /**
     * Find active assets on at least one watchlist, with the same pricing filters as
     * [findHeldAssetsForPricing] (active, non-empty code, not PRIVATE). A watched-only asset
     * has no holdings, so without this the scheduled refresh never prices it.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND a.marketCode <> 'PRIVATE' " +
            "AND EXISTS (SELECT 1 FROM WatchlistItem w WHERE w.asset = a)"
    )
    fun findWatchedAssetsForPricing(): Stream<Asset>

    /**
     * Find active assets on the synthetic INDEX market. These are reference
     * benchmarks (no holdings) that the scheduled refresh fetches alongside
     * held assets so dashboards always show fresh index quotes.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND a.marketCode = 'INDEX'"
    )
    fun findActiveIndexAssets(): List<Asset>

    /**
     * Find all assets owned by a specific user with a specific category.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.systemUser.id = :systemUserId AND a.category = :category"
    )
    fun findBySystemUserIdAndCategory(
        @Param("systemUserId") systemUserId: String,
        @Param("category") category: String
    ): List<Asset>

    /**
     * Find all assets owned by a specific user.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.systemUser.id = :systemUserId"
    )
    fun findBySystemUserId(
        @Param("systemUserId") systemUserId: String
    ): List<Asset>

    /**
     * Search user's assets by code or name (case-insensitive partial match).
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.systemUser.id = :userId " +
            "AND (LOWER(a.code) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR LOWER(a.name) LIKE LOWER(CONCAT('%', :keyword, '%')))"
    )
    fun searchByUserAndCodeOrName(
        @Param("userId") userId: String,
        @Param("keyword") keyword: String
    ): List<Asset>

    /**
     * Active, coded assets in [categories] with no classification data yet: a fund (category in
     * [fundCategories]) has no exposures, anything else has no classifications. Candidates for
     * the classification backfill; see `ClassificationRefreshService.backfill`. A user-owned
     * (private) asset is never a candidate: its code is not a listed symbol.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND a.systemUser IS NULL " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND UPPER(a.category) IN :categories " +
            "AND ((UPPER(a.category) IN :fundCategories " +
            "AND NOT EXISTS (SELECT ae.id FROM AssetExposure ae WHERE ae.asset = a)) " +
            "OR (UPPER(a.category) NOT IN :fundCategories " +
            "AND NOT EXISTS (SELECT ac.id FROM AssetClassification ac WHERE ac.asset = a))) " +
            "ORDER BY a.id"
    )
    fun findUnclassified(
        @Param("categories") categories: Collection<String>,
        @Param("fundCategories") fundCategories: Collection<String>
    ): List<Asset>

    /**
     * Find all active ETF assets for classification refresh.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND UPPER(a.category) IN ('ETF', 'EXCHANGE TRADED FUND', 'MUTUAL FUND') " +
            "AND a.code IS NOT NULL AND a.code <> ''"
    )
    fun findActiveEtfs(): List<Asset>

    /**
     * Find all active Equity assets for classification refresh.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND UPPER(a.category) IN ('EQUITY', 'COMMON STOCK') " +
            "AND a.code IS NOT NULL AND a.code <> ''"
    )
    fun findActiveEquities(): List<Asset>

    /**
     * Find active ETF assets *due* for a classification refresh: never checked, or last checked
     * before [cutoff]. Ordered so never-checked assets (NULL) and the longest-stale come first -
     * this is what makes the refresh resume-aware instead of re-hammering the same head of the
     * list every run. See `ClassificationRefreshService`.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND UPPER(a.category) IN ('ETF', 'EXCHANGE TRADED FUND', 'MUTUAL FUND') " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND (a.classificationCheckedAt IS NULL OR a.classificationCheckedAt < :cutoff) " +
            "ORDER BY a.classificationCheckedAt ASC NULLS FIRST"
    )
    fun findEtfsDueForClassification(
        @Param("cutoff") cutoff: LocalDate
    ): List<Asset>

    /**
     * Find active Equity assets *due* for a classification refresh. Mirrors
     * [findEtfsDueForClassification] for the equity category set.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.status = com.beancounter.common.model.Status.Active " +
            "AND UPPER(a.category) IN ('EQUITY', 'COMMON STOCK') " +
            "AND a.code IS NOT NULL AND a.code <> '' " +
            "AND (a.classificationCheckedAt IS NULL OR a.classificationCheckedAt < :cutoff) " +
            "ORDER BY a.classificationCheckedAt ASC NULLS FIRST"
    )
    fun findEquitiesDueForClassification(
        @Param("cutoff") cutoff: LocalDate
    ): List<Asset>

    fun countByAccountingTypeId(id: String): Long

    /**
     * Group asset count by [Asset.marketCode]. Surfaced as the
     * `beancounter.asset.count.by_market` MultiGauge — see
     * [com.beancounter.marketdata.metrics.EntityCountMetrics].
     */
    @Query(
        "SELECT new com.beancounter.marketdata.metrics.MarketCount(a.marketCode, COUNT(a)) " +
            "FROM Asset a GROUP BY a.marketCode ORDER BY COUNT(a) DESC"
    )
    fun countByMarketCode(): List<com.beancounter.marketdata.metrics.MarketCount>

    /**
     * Search all assets in the database by code or name (case-insensitive partial match).
     * Used for local-only asset lookup to find assets without calling external providers.
     * Returns distinct assets to avoid duplicates when same asset is held in multiple portfolios.
     */
    @Query(
        "SELECT DISTINCT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE (LOWER(a.code) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR LOWER(a.name) LIKE LOWER(CONCAT('%', :keyword, '%'))) " +
            "ORDER BY a.code"
    )
    fun searchByCodeOrName(
        @Param("keyword") keyword: String
    ): List<Asset>

    /**
     * Active, shared (unowned) assets on [marketCodes] that FIGI has not yet resolved to a
     * composite FIGI, ordered by id after the [after] cursor. Owned assets are private to
     * their user and never sent to OpenFIGI.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE a.compositeFigi IS NULL " +
            "AND a.systemUser IS NULL " +
            "AND a.status = com.beancounter.common.model.Status.Active " +
            "AND a.code IS NOT NULL AND TRIM(a.code) <> '' " +
            "AND a.marketCode IN :marketCodes " +
            "AND a.id > :after " +
            "ORDER BY a.id"
    )
    fun findWithoutCompositeFigi(
        @Param("marketCodes") marketCodes: Collection<String>,
        @Param("after") after: String,
        pageable: Pageable
    ): List<Asset>

    /**
     * Set only the composite FIGI, and only while it is still null, so a slow provider lookup
     * never writes back stale columns or replaces a value another path set meanwhile.
     * Returns the rows changed: 0 when the asset is gone or already has a composite FIGI.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Asset a SET a.compositeFigi = :compositeFigi " +
            "WHERE a.id = :id AND a.compositeFigi IS NULL"
    )
    fun updateCompositeFigi(
        @Param("id") id: String,
        @Param("compositeFigi") compositeFigi: String
    ): Int

    /**
     * An owner's active assets on [marketCode] in [categories] (upper case) that an active
     * portfolio of the owner's own holds on [heldOn] (the where-held rule, [TRN_HOLDS_ASSET];
     * a portfolio only shared with the owner does not count), longest unvalued first: by the date each was last valued
     * (never valued first), then by the name of the institution each names (those naming
     * none last), then by asset name. Names compare without regard to case.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "LEFT JOIN Institution i ON i.id = a.institutionId " +
            "WHERE " + OWNED_HELD_ASSET +
            "AND UPPER(a.category) IN :categories " +
            "ORDER BY a.valuedAt ASC NULLS FIRST, LOWER(i.name) ASC NULLS LAST, LOWER(a.name), a.id"
    )
    fun findOwnedForValuation(
        @Param("ownerId") ownerId: String,
        @Param("marketCode") marketCode: String,
        @Param("categories") categories: Collection<String>,
        @Param("heldOn") heldOn: LocalDate
    ): List<Asset>

    /**
     * An owner's assets that wait on an institution: the ones that [OWNED_HELD_ASSET] holds
     * and that name none, by name without regard to case. Which categories take one is
     * [com.beancounter.common.model.AssetTraits.takesInstitution]'s to say, so the caller
     * filters these by it.
     */
    @Query(
        "SELECT a FROM Asset a LEFT JOIN FETCH a.systemUser LEFT JOIN FETCH a.accountingType " +
            "WHERE " + OWNED_HELD_ASSET +
            "AND a.institutionId IS NULL " +
            "ORDER BY LOWER(a.name), a.id"
    )
    fun findOwnedWithoutInstitution(
        @Param("ownerId") ownerId: String,
        @Param("marketCode") marketCode: String,
        @Param("heldOn") heldOn: LocalDate
    ): List<Asset>

    /**
     * Which of the owner's own active portfolios hold each of [assetIds] on [heldOn], by the
     * rule [findOwnedForValuation] lists by: one row per asset and portfolio.
     */
    @Query(
        "SELECT DISTINCT a.id AS assetId, t.portfolio.id AS portfolioId " +
            "FROM Trn t LEFT JOIN t.cashAsset c JOIN Asset a ON a.id IN :assetIds " +
            "WHERE " + TRN_HOLDS_ASSET + " AND t.portfolio.owner.id = :ownerId"
    )
    fun findOwnHoldingPortfolios(
        @Param("ownerId") ownerId: String,
        @Param("assetIds") assetIds: Collection<String>,
        @Param("heldOn") heldOn: LocalDate
    ): List<HoldingPortfolio>

    /**
     * Set only the date each of [ids] was last valued, and only forwards: an asset already
     * valued on or after [date] keeps its date. Returns the rows changed. Clears the
     * persistence context, so load what you return after calling this.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Asset a SET a.valuedAt = :date " +
            "WHERE a.id IN :ids AND (a.valuedAt IS NULL OR a.valuedAt < :date)"
    )
    fun stampValuedAt(
        @Param("ids") ids: Collection<String>,
        @Param("date") date: LocalDate
    ): Int

    /**
     * Leave every asset that names [institutionId] without an institution. Returns the rows changed.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("UPDATE Asset a SET a.institutionId = NULL WHERE a.institutionId = :institutionId")
    fun clearInstitution(
        @Param("institutionId") institutionId: String
    ): Int

    /**
     * Move the owner's assets, and no one else's, from the institution [from] to [into].
     * Returns the rows changed.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Asset a SET a.institutionId = :into " +
            "WHERE a.institutionId = :from AND a.systemUser.id = :ownerId"
    )
    fun moveInstitution(
        @Param("ownerId") ownerId: String,
        @Param("from") from: String,
        @Param("into") into: String
    ): Int

    /**
     * The institutions the owner's assets name, each with the latest date one of those
     * assets was valued (null when none has been).
     */
    @Query(
        "SELECT a.institutionId AS institutionId, MAX(a.valuedAt) AS lastValued FROM Asset a " +
            "WHERE a.systemUser.id = :ownerId AND a.institutionId IS NOT NULL " +
            "GROUP BY a.institutionId"
    )
    fun findInstitutionUse(
        @Param("ownerId") ownerId: String
    ): List<InstitutionUse>

    /** The asset [id] when [ownerId] owns it; another user's is as good as absent. */
    fun findByIdAndSystemUserId(
        id: String,
        ownerId: String
    ): Optional<Asset>

    /** Whether any of the owner's assets names the institution. */
    fun existsByInstitutionIdAndSystemUserId(
        institutionId: String,
        systemUserId: String
    ): Boolean
}

/** An institution an owner's assets name, and when one of them was last valued. */
interface InstitutionUse {
    val institutionId: String
    val lastValued: LocalDate?
}

/** A portfolio that holds an asset. */
interface HoldingPortfolio {
    val assetId: String
    val portfolioId: String
}