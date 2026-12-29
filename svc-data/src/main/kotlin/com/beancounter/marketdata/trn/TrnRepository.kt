package com.beancounter.marketdata.trn

import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.trn.analysis.TrnAnalysisRepository
import com.beancounter.marketdata.trn.broker.TrnBrokerRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository
import org.springframework.data.repository.query.Param
import java.time.LocalDate
import java.util.Optional

/** The entries that move the cash asset given as the query's second parameter. */
private const val MOVES_CASH_ASSET =
    "(t.cashAsset.id = ?2 or (t.asset.id = ?2 and t.trnType in ('FX_BUY', 'BALANCE'))) "

/**
 * CRUD Repo for business transactions.
 * Broker-related queries are in [TrnBrokerRepository].
 * Analysis and reporting queries are in [TrnAnalysisRepository].
 *
 * Queries returning Collection<Trn> use JOIN FETCH to avoid N+1 on
 * the ManyToOne associations that Hibernate would otherwise load individually.
 */
interface TrnRepository :
    CrudRepository<Trn, String>,
    TrnBrokerRepository,
    TrnAnalysisRepository {
    /**
     * Find transactions for position building. Only SETTLED transactions are included
     * in holdings calculations.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.tradeDate <= ?2 " +
            "and t.status = ?3 " +
            "order by t.tradeDate, t.asset.code, t.createdAt"
    )
    fun findByPortfolioId(
        portfolioId: String,
        tradeDate: LocalDate,
        status: TrnStatus
    ): Collection<Trn>

    /**
     * Bulk delete of a portfolio's transactions. Issued as a single SQL
     * DELETE (not a select-then-remove) so it is idempotent: if the rows are
     * already gone — e.g. removed by the legacy `ON DELETE CASCADE` on
     * `trn.portfolio_id` when the portfolio itself is deleted — it simply
     * affects 0 rows instead of raising StaleStateException. See offboarding
     * (Sentry DATA-5P / DATA-5Q).
     */
    @Modifying
    @Query("DELETE FROM Trn t WHERE t.portfolio.id = :portfolioId")
    fun deleteByPortfolioId(
        @Param("portfolioId") portfolioId: String
    ): Long

    /**
     * Bulk delete of every transaction whose trade asset is [assetId].
     * Idempotent for the same reason as [deleteByPortfolioId]; cash-asset
     * references (a different column) are untouched — see [existsByCashAssetId].
     */
    @Modifying
    @Query("DELETE FROM Trn t WHERE t.asset.id = :assetId")
    fun deleteByAssetId(
        @Param("assetId") assetId: String
    ): Long

    /**
     * True if any transaction holds the asset as its trade asset.
     * Used by admin asset-delete to refuse deletion when the asset is
     * referenced by trades.
     */
    fun existsByAssetId(assetId: String): Boolean

    /**
     * True if any transaction uses the asset as its cash settlement asset.
     * Cash-asset references survive `deleteByAssetId` (they reference a
     * different column) and must be checked separately before delete.
     */
    fun existsByCashAssetId(assetId: String): Boolean

    /** The portfolios with a transaction in the asset, or one that settles its cash to it. */
    @Query(
        "select distinct p from Trn t join t.portfolio p " +
            "where t.asset.id = :assetId or t.cashAsset.id = :assetId"
    )
    fun findPortfoliosUsing(
        @Param("assetId") assetId: String
    ): List<Portfolio>

    @Modifying
    @Query("UPDATE Trn t SET t.cashAsset = null WHERE t.cashAsset.id = :assetId")
    fun clearCashAssetReferences(
        @Param("assetId") assetId: String
    ): Int

    /** Has [toId] pay for every trade that [fromId] was chosen to pay for. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Trn t SET t.cashPortfolioId = :toId WHERE t.cashPortfolioId = :fromId")
    fun replaceCashPortfolio(
        @Param("fromId") fromId: String,
        @Param("toId") toId: String
    ): Int

    fun findByPortfolioIdAndId(
        portfolioId: String,
        trnId: String
    ): Optional<Trn>

    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.asset.id = ?2 " +
            "and t.trnType in (?3) " +
            "order by t.tradeDate desc, t.asset.code, t.createdAt desc"
    )
    fun findByPortfolioIdAndAssetIdAndTrnType(
        portfolioId: String,
        assetId: String,
        trnType: List<TrnType>
    ): Collection<Trn>

    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.asset.id = ?2 " +
            "and t.tradeDate <= ?3 " +
            "and t.status = com.beancounter.common.model.TrnStatus.SETTLED " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findSettledByPortfolioIdAndAssetIdUpTo(
        id: String,
        assetId: String,
        tradeDate: LocalDate
    ): Collection<Trn>

    /**
     * Settled imported holdings of an asset (ADDs with a cost date) in active portfolios that
     * were held on [recordDate] by their cost date but not yet traded: costDate <= recordDate <
     * tradeDate. Dividends only; see svc-event's cost-dated holdings.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "where t.asset.id = :assetId " +
            "and t.trnType = com.beancounter.common.model.TrnType.ADD " +
            "and t.status = com.beancounter.common.model.TrnStatus.SETTLED " +
            "and t.costDate <= :recordDate " +
            "and t.tradeDate > :recordDate " +
            "and t.portfolio.active = true " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findCostDatedAdds(
        @Param("assetId") assetId: String,
        @Param("recordDate") recordDate: LocalDate
    ): Collection<Trn>

    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.asset.id = ?2 " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findByPortfolioIdAndAssetId(
        portfolioId: String,
        assetId: String
    ): Collection<Trn>

    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.asset.id = ?2 " +
            "and t.trnType = ?3 " +
            "and t.tradeDate >= ?4 " +
            "and t.tradeDate <= ?5 " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findExisting(
        portfolio: String,
        asset: String,
        trnType: TrnType,
        tradeDate: LocalDate,
        endDate: LocalDate
    ): Collection<Trn>

    /**
     * Find transactions for a portfolio with a specific status.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.status = ?2 " +
            "order by t.tradeDate desc, t.createdAt desc"
    )
    fun findByPortfolioIdAndStatus(
        portfolioId: String,
        status: TrnStatus
    ): Collection<Trn>

    /**
     * Find EVENT transactions (DIVI, SPLIT) with a specific status where tradeDate
     * is on or before the given date. Used by the auto-settle scheduler to find
     * PROPOSED event transactions that are due for settlement.
     * TRADE transactions (BUY, SELL, etc.) are NOT included.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.status = ?1 " +
            "and t.trnType in (?2) " +
            "and t.tradeDate <= ?3 " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findDueEventTransactions(
        status: TrnStatus,
        eventTypes: List<TrnType>,
        tradeDate: LocalDate
    ): Collection<Trn>

    /**
     * Trns of the days [from] one [to] another that were recorded without one of their rates. One of type
     * [unrated] needs none.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.status = :status " +
            "and t.trnType <> :unrated " +
            "and t.tradeDate between :from and :to " +
            "and (t.tradePortfolioRate = 0 or t.tradeBaseRate = 0 or t.tradeCashRate = 0) " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findWithoutRates(
        status: TrnStatus,
        unrated: TrnType,
        from: LocalDate,
        to: LocalDate
    ): Collection<Trn>

    /**
     * Find transactions with a specific status for portfolios owned by the given user, bounded to
     * those whose tradeDate is on or before [asAt]. Used for the cross-portfolio proposed-review
     * view — `asAt` defaults to today at the controller, so not-yet-due (future-dated) proposed
     * transactions stay hidden until their date arrives.
     *
     * Auto-settle cash legs (provider BC-AUTO) are excluded: they are derivative
     * of their parent trade and settle in sync with it, so they are not
     * independently actionable in the proposed/unsettled review.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.status = ?1 " +
            "and t.portfolio.owner = ?2 " +
            "and t.tradeDate <= ?3 " +
            "and t.callerRef.provider <> '" + CallerRef.AUTO_SETTLE + "' " +
            "order by t.tradeDate desc, t.createdAt desc"
    )
    fun findByStatusAndPortfolioOwner(
        status: TrnStatus,
        owner: SystemUser,
        asAt: LocalDate
    ): Collection<Trn>

    /**
     * Count transactions with a specific status for portfolios owned by the given user, bounded to
     * those whose tradeDate is on or before [asAt] and whose provider is none of
     * [excludedProviders] (never empty: auto-settle legs are always left out).
     */
    @Query(
        "select count(t) from Trn t " +
            "where t.status = ?1 " +
            "and t.portfolio.owner = ?2 " +
            "and t.tradeDate <= ?3 " +
            "and t.callerRef.provider not in ?4"
    )
    fun countByStatusAndPortfolioOwner(
        status: TrnStatus,
        owner: SystemUser,
        asAt: LocalDate,
        excludedProviders: Collection<String>
    ): Long

    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.status = ?1 " +
            "and t.portfolio.id in ?2 " +
            "and t.tradeDate <= ?3 " +
            "and t.callerRef.provider <> '" + CallerRef.AUTO_SETTLE + "' " +
            "order by t.tradeDate desc, t.createdAt desc"
    )
    fun findByStatusAndPortfolioIdIn(
        status: TrnStatus,
        portfolioIds: Collection<String>,
        asAt: LocalDate
    ): Collection<Trn>

    @Query(
        "select count(t) from Trn t " +
            "where t.status = ?1 " +
            "and t.portfolio.id in ?2 " +
            "and t.tradeDate <= ?3 " +
            "and t.callerRef.provider not in ?4"
    )
    fun countByStatusAndPortfolioIdIn(
        status: TrnStatus,
        portfolioIds: Collection<String>,
        asAt: LocalDate,
        excludedProviders: Collection<String>
    ): Long

    /**
     * Find all transactions with a specific status whose tradeDate falls within the
     * inclusive [from]..[to] window, for portfolios owned by the given user. Used by
     * the cross-portfolio Transactions review page, which filters by a date range.
     *
     * Auto-settle cash legs (provider BC-AUTO) are excluded — they are derivative
     * of their parent trade, so the review shows the trade, not its plumbing.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.status = ?1 " +
            "and t.portfolio.owner = ?2 " +
            "and t.tradeDate >= ?3 " +
            "and t.tradeDate <= ?4 " +
            "and t.callerRef.provider <> '" + CallerRef.AUTO_SETTLE + "' " +
            "order by t.portfolio.code, t.asset.code, t.createdAt"
    )
    fun findByStatusAndPortfolioOwnerAndTradeDateBetween(
        status: TrnStatus,
        owner: SystemUser,
        from: LocalDate,
        to: LocalDate
    ): Collection<Trn>

    /**
     * Find all SETTLED transactions for a portfolio where the cash settlement asset matches
     * and trade date is on or before the specified date.
     * This is used for the Cash Ladder feature to show all transactions that
     * impacted a specific cash position (account).
     *
     * Includes:
     * - Transactions where cashAsset matches (BUY, SELL, DIVI, DEPOSIT, WITHDRAWAL, etc.)
     * - FX_BUY transactions where asset matches (the purchased currency)
     * - BALANCE transactions where asset matches, which set the account's balance
     *
     * Newest first. A BALANCE applies last on its day ([TrnType.sameDayOrder]), so it comes first in it.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and " + MOVES_CASH_ASSET +
            "and t.tradeDate <= ?3 " +
            "and t.status = ?4 " +
            "order by t.tradeDate desc, case when t.trnType = 'BALANCE' then 0 else 1 end, t.createdAt desc"
    )
    fun findByPortfolioIdAndCashAssetId(
        portfolioId: String,
        cashAssetId: String,
        asAt: LocalDate,
        status: TrnStatus
    ): Collection<Trn>

    /**
     * The owner's portfolios, other than this one, with any entry that moves the account, settled or not:
     * those that may hold money in it.
     */
    @Query(
        "select distinct t.portfolio.id from Trn t " +
            "where t.portfolio.owner.id = ?1 and t.portfolio.id <> ?3 and " + MOVES_CASH_ASSET
    )
    fun findOtherPortfolioIdsWithCash(
        ownerId: String,
        cashAssetId: String,
        portfolioId: String
    ): List<String>

    /**
     * PROPOSED DEPOSIT / WITHDRAWAL legs for a portfolio, bounded to those due on
     * or before [asAt]. Feeds the "earmarked cash" figure: cash reserved by
     * unsettled cash legs that will move a cash asset once they settle. The legs of
     * [excludeProvider] are left out: a proposed payslip's salary is a DEPOSIT, and
     * earmarking it would show the gross, because its DEDUCTION legs are not read here.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset join fetch t.tradeCurrency join fetch t.portfolio " +
            "left join fetch t.cashAsset left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.status = com.beancounter.common.model.TrnStatus.PROPOSED " +
            "and t.trnType in (" +
            "com.beancounter.common.model.TrnType.DEPOSIT, " +
            "com.beancounter.common.model.TrnType.WITHDRAWAL) " +
            "and t.tradeDate <= ?2 " +
            "and (t.callerRef.provider is null or t.callerRef.provider <> ?3) " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findProposedCashLegs(
        portfolioId: String,
        asAt: java.time.LocalDate,
        excludeProvider: String
    ): Collection<Trn>

    /**
     * Find all transactions for a portfolio that belong to a specific rebalance model.
     * Used for model-level position tracking to show only quantities attributable to a model.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.portfolio.id = ?1 " +
            "and t.modelId = ?2 " +
            "and t.status = ?3 " +
            "order by t.tradeDate asc, t.createdAt asc"
    )
    fun findByPortfolioIdAndModelId(
        portfolioId: String,
        modelId: String,
        status: TrnStatus
    ): Collection<Trn>

    /**
     * Find distinct asset IDs across the given portfolio IDs.
     * Used to identify which assets belong to specific portfolios for filtering.
     */
    @Query(
        "select distinct t.asset.id from Trn t " +
            "where t.portfolio.id in (?1)"
    )
    fun findDistinctAssetIdsByPortfolioIds(portfolioIds: Collection<String>): Collection<String>

    /** The portfolio's transaction with this caller reference, if one is recorded. */
    fun findByPortfolioIdAndCallerRefProviderAndCallerRefBatchAndCallerRefCallerId(
        portfolioId: String,
        provider: String,
        batch: String,
        callerId: String
    ): Optional<Trn>

    /**
     * Find sibling transactions grouped under the same caller_ref provider + batch.
     * Used by auto-settle to find the WITHDRAWAL + DEPOSIT pair it emitted for a
     * given parent trade (parent.callerId stamped as the batch on the children).
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.callerRef.provider = :provider " +
            "and t.callerRef.batch = :batch"
    )
    fun findByCallerRefProviderAndCallerRefBatch(
        @Param("provider") provider: String,
        @Param("batch") batch: String
    ): List<Trn>

    /**
     * Every transaction under [provider] in the given portfolios. Payslip history reads its
     * legs (provider PAYSLIP) with this.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.callerRef.provider = :provider " +
            "and t.portfolio.id in :portfolioIds"
    )
    fun findByCallerRefProviderAndPortfolioIdIn(
        @Param("provider") provider: String,
        @Param("portfolioIds") portfolioIds: Collection<String>
    ): List<Trn>

    /**
     * True when [ownerId] holds a transaction under [provider] whose callerId starts with
     * [callerIdPrefix], in any of their portfolios. A payslip's legs carry `<payDate>-N`.
     */
    @Query(
        "select count(t) > 0 from Trn t " +
            "where t.callerRef.provider = :provider " +
            "and t.portfolio.owner.id = :ownerId " +
            "and t.callerRef.callerId like :callerIdPrefix"
    )
    fun existsByProviderOwnerAndCallerIdPrefix(
        @Param("provider") provider: String,
        @Param("ownerId") ownerId: String,
        @Param("callerIdPrefix") callerIdPrefix: String
    ): Boolean

    /**
     * Whether the balance of the account [cashAssetId] in [portfolioId] was set from [from] on and
     * before [before]. It is what its day closed on, so one set on [from] counts.
     */
    @Query(
        "select count(t) > 0 from Trn t " +
            "where t.portfolio.id = :portfolioId and t.asset.id = :cashAssetId " +
            "and t.trnType = com.beancounter.common.model.TrnType.BALANCE " +
            "and t.status = com.beancounter.common.model.TrnStatus.SETTLED " +
            "and t.tradeDate >= :from and t.tradeDate < :before"
    )
    fun isBalanceSet(
        @Param("portfolioId") portfolioId: String,
        @Param("cashAssetId") cashAssetId: String,
        @Param("from") from: LocalDate,
        @Param("before") before: LocalDate
    ): Boolean

    /**
     * The trades dated on or before [day] that settle after it, with a cash leg on the account
     * [cashAssetId] in [portfolioId].
     */
    @Query(
        "select t from Trn t where t.tradeDate <= :day and t.id in (" +
            "select leg.settlesTrnId from Trn leg " +
            "where leg.portfolio.id = :portfolioId and leg.asset.id = :cashAssetId " +
            "and leg.callerRef.provider = '" + CallerRef.AUTO_SETTLE + "' " +
            "and leg.settleDate > :day)"
    )
    fun findTradesSettlingAcross(
        @Param("portfolioId") portfolioId: String,
        @Param("cashAssetId") cashAssetId: String,
        @Param("day") day: LocalDate
    ): List<Trn>

    /** The cash legs that settle the trade [settlesTrnId]. */
    fun findBySettlesTrnId(settlesTrnId: String): List<Trn>

    fun existsBySettlesTrnId(settlesTrnId: String): Boolean

    /**
     * The trades of [callerId], which an auto-settle leg carries as its batch: more than one when
     * several share it. For a leg that does not name its trade in [Trn.settlesTrnId]. Not
     * owner-scoped, as the leg may sit in another owner's funding portfolio; callers
     * filter the result by view access.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio p " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.callerRef.callerId = :callerId " +
            "and t.callerRef.provider <> '" + CallerRef.AUTO_SETTLE + "'"
    )
    fun findByTradeCallerId(
        @Param("callerId") callerId: String
    ): List<Trn>

    /**
     * PROPOSED trigger-type trades that carry no auto-settle (BC-AUTO) cash legs.
     * Feeds the one-off backfill that emits the compensating pair for trades
     * created / unsettled before leg status mirrored the parent. Trades without a
     * funding link or with a zero cash amount are pruned downstream by
     * [com.beancounter.marketdata.cash.CashAutoSettleService] (it no-ops), so this
     * only needs to exclude trades that already have legs.
     */
    @Query(
        "select t from Trn t " +
            "join fetch t.asset " +
            "join fetch t.tradeCurrency " +
            "join fetch t.portfolio " +
            "left join fetch t.cashAsset " +
            "left join fetch t.cashCurrency " +
            "where t.status = com.beancounter.common.model.TrnStatus.PROPOSED " +
            "and t.trnType in (:types) " +
            "and not exists (" +
            "select 1 from Trn l " +
            "where l.settlesTrnId = t.id " +
            "or (l.settlesTrnId is null " +
            "and l.callerRef.provider = '" + CallerRef.AUTO_SETTLE + "' " +
            "and l.callerRef.batch = t.callerRef.callerId " +
            "and l.portfolio.owner = t.portfolio.owner)" +
            ")"
    )
    fun findProposedMissingAutoSettleLegs(
        @Param("types") types: Collection<TrnType>
    ): List<Trn>

    /**
     * Earliest SETTLED tradeDate for this asset across every portfolio that has ever held it.
     * Anchors price backfill: if portfolio A imported trades since 2020 and portfolio B since 2010,
     * backfill must reach 2010 for the wealth-performance "ALL" chart to be drawable.
     */
    @Query(
        "select min(t.tradeDate) from Trn t " +
            "where t.asset.id = :assetId " +
            "and t.status = com.beancounter.common.model.TrnStatus.SETTLED"
    )
    fun findEarliestTradeDateByAssetId(
        @Param("assetId") assetId: String
    ): LocalDate?

    /**
     * Group transaction count by [com.beancounter.common.model.TrnType].
     * Surfaced as the `beancounter.transaction.count.by_type` MultiGauge.
     */
    @Query(
        "SELECT new com.beancounter.marketdata.metrics.TypeCount(CAST(t.trnType AS string), COUNT(t)) " +
            "FROM Trn t GROUP BY t.trnType ORDER BY COUNT(t) DESC"
    )
    fun countByTrnType(): List<com.beancounter.marketdata.metrics.TypeCount>

    /**
     * A portfolio's settled trns of [types] for an asset, up to a date. An imported holding
     * (an ADD with a cost date) counts from its cost date, as its dividends do.
     */
    @Query(
        "select t from Trn t " +
            "where t.portfolio.id = :portfolioId and t.asset.id = :assetId " +
            "and (t.tradeDate <= :date or (t.trnType = com.beancounter.common.model.TrnType.ADD " +
            "and t.costDate <= :date)) " +
            "and t.trnType in :types and t.status = com.beancounter.common.model.TrnStatus.SETTLED"
    )
    fun findHoldingTrns(
        @Param("portfolioId") portfolioId: String,
        @Param("assetId") assetId: String,
        @Param("date") date: LocalDate,
        @Param("types") types: Collection<TrnType>
    ): List<Trn>
}