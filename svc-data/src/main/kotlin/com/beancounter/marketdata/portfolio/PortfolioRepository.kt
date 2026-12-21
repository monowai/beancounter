package com.beancounter.marketdata.portfolio

import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository
import org.springframework.data.repository.query.Param
import java.time.LocalDate
import java.util.Optional

/**
 * The one rule for "an active portfolio holds asset `a` on or before `:heldOn`", as a JPQL
 * predicate over a trn `t` and the asset `c` it settles through. A trn in the asset counts;
 * one that only settles through it does not, except for a private bank account: it is often
 * funded only as settlement (salary, proceeds), so it is held wherever it settles. Generic
 * currency cash stays out, or every portfolio settling in USD would hold USD. Any trn status
 * counts. Shared by where-held ([PortfolioRepository.findDistinctPortfolioByAssetIdAndTradeDate])
 * and the valuation list, so the two always agree.
 */
const val TRN_HOLDS_ASSET: String =
    "((t.asset.id = a.id and (c.id is null or c.id <> a.id)) " +
        "or (c.id = a.id and c.marketCode = '" + AssetTraits.PRIVATE_MARKET + "' " +
        "and upper(c.category) = '" + AssetCategory.ACCOUNT + "')) " +
        "and t.tradeDate <= :heldOn " +
        "and t.portfolio.active = true"

/**
 * Portfolio CRUD interface.
 */
interface PortfolioRepository : CrudRepository<Portfolio, String> {
    fun findByCodeAndOwner(
        code: String,
        systemUser: SystemUser
    ): Optional<Portfolio>

    fun findByOwner(
        systemUser: SystemUser,
        sort: Sort = Sort.by(Sort.Order.asc("code"))
    ): Iterable<Portfolio>

    fun findByOwnerAndActive(
        systemUser: SystemUser,
        active: Boolean,
        sort: Sort = Sort.by(Sort.Order.asc("code"))
    ): Iterable<Portfolio>

    fun findByActive(
        active: Boolean,
        sort: Sort = Sort.by(Sort.Order.asc("code"))
    ): Iterable<Portfolio>

    /** The active portfolios that hold the asset on or before [tradeDate]: see [TRN_HOLDS_ASSET]. */
    @Query(
        "select distinct t.portfolio from Trn t left join t.cashAsset c join Asset a on a.id = :assetId " +
            "where " + TRN_HOLDS_ASSET
    )
    fun findDistinctPortfolioByAssetIdAndTradeDate(
        @Param("assetId") assetId: String,
        @Param("heldOn") tradeDate: LocalDate
    ): Collection<Portfolio>

    /** Clears the default broker on every portfolio naming [brokerId], before that broker is deleted. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Portfolio p set p.defaultBrokerId = null where p.defaultBrokerId = :brokerId")
    fun clearDefaultBroker(
        @Param("brokerId") brokerId: String
    ): Int

    /** Clears the default broker on every portfolio naming one of [ownerId]'s brokers, before they are erased. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Portfolio p set p.defaultBrokerId = null " +
            "where p.defaultBrokerId in (select b.id from Broker b where b.owner.id = :ownerId)"
    )
    fun clearDefaultBrokersOfOwner(
        @Param("ownerId") ownerId: String
    ): Int

    /**
     * Bulk idempotent delete of every portfolio owned by [ownerId]. Issued as a
     * single SQL DELETE rather than a select-then-remove loop, so concurrent or
     * repeated offboarding calls (e.g. the bc-view wizard firing /offboard/wealth
     * and /offboard/account in parallel) affect 0 rows instead of raising
     * StaleObjectStateException. Matches the pattern used by
     * TrnRepository.deleteByPortfolioId (Sentry DATA-5P / DATA-5Q).
     */
    @Modifying
    @Query("delete from Portfolio p where p.owner.id = :ownerId")
    fun deleteByOwnerId(
        @Param("ownerId") ownerId: String
    ): Long
}