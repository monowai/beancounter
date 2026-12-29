package com.beancounter.position.performance.cache

import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.KeyGenUtils
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.LocalDateTime

@Service
@Primary
class JpaPerformanceCacheService(
    private val repository: PerformanceSnapshotRepository,
    private val dateUtils: DateUtils = DateUtils()
) : PerformanceCacheService {
    private val log = LoggerFactory.getLogger(JpaPerformanceCacheService::class.java)
    private val keyGen = KeyGenUtils()

    override fun findAllSnapshots(key: SeriesKey): List<CachedSnapshot> {
        val entities =
            repository.findByPortfolioIdAndCurrencyAndAlsoLeftOutOrderByValuationDate(
                key.portfolioId,
                key.currency,
                key.alsoLeftOut
            )
        log.trace("Cache lookup all: {}, found={}", key, entities.size)
        return entities.map { it.toCachedSnapshot() }
    }

    override fun findSnapshots(
        key: SeriesKey,
        dates: List<LocalDate>
    ): List<CachedSnapshot> {
        val entities =
            repository.findByPortfolioIdAndCurrencyAndAlsoLeftOutAndValuationDateIn(
                key.portfolioId,
                key.currency,
                key.alsoLeftOut,
                dates
            )
        log.trace("Cache lookup: {}, requested={}, found={}", key, dates.size, entities.size)
        return entities.map { it.toCachedSnapshot() }
    }

    @Transactional
    override fun storeSnapshots(
        key: SeriesKey,
        snapshots: List<CachedSnapshot>
    ) {
        // Application-level upsert: load existing rows for the requested dates,
        // mutate them in place (JPA UPDATE on flush), and insert new entities
        // for missing dates. The previous delete+insert pattern produced
        // duplicate-key violations on uk_portfolio_date when two concurrent
        // GET /{code}/performance requests both missed the cache and tried to
        // write the same row (POSITION-2Q in Sentry).
        // Nothing to store is not a series: an empty NOT IN would delete every row.
        if (snapshots.isEmpty()) return
        val datesToStore = snapshots.map { it.valuationDate }
        // The snapshots are one recompute's series and replace the cache. Rows on
        // other dates come from an earlier pass (another window's date grid, or
        // older TWR rules) and would make the cached series jump between passes.
        repository.deleteByPortfolioIdAndCurrencyAndAlsoLeftOutAndValuationDateNotIn(
            key.portfolioId,
            key.currency,
            key.alsoLeftOut,
            datesToStore
        )
        val existingByDate =
            repository
                .findByPortfolioIdAndCurrencyAndAlsoLeftOutAndValuationDateIn(
                    key.portfolioId,
                    key.currency,
                    key.alsoLeftOut,
                    datesToStore
                ).associateBy { it.valuationDate }
        val toSave =
            snapshots.map { snapshot ->
                existingByDate[snapshot.valuationDate]?.copy(
                    marketValue = snapshot.marketValue,
                    externalCashFlow = snapshot.externalCashFlow,
                    netContributions = snapshot.netContributions,
                    cumulativeDividends = snapshot.cumulativeDividends,
                    cumulativeIncome = snapshot.cumulativeIncome,
                    holdsUnits = snapshot.holdsUnits,
                    valueBeforeFlow = snapshot.valueBeforeFlow,
                    growthValue = snapshot.growthValue,
                    owes = snapshot.owes,
                    isUnpaid = snapshot.isUnpaid,
                    charted = snapshot.charted,
                    measuredValue = snapshot.measuredValue,
                    leftOut = snapshot.leftOut,
                    assetIds = snapshot.assetIds.joinToString(",")
                ) ?: PerformanceSnapshotEntity(
                    id = keyGen.id,
                    portfolioId = key.portfolioId,
                    currency = key.currency,
                    valuationDate = snapshot.valuationDate,
                    marketValue = snapshot.marketValue,
                    externalCashFlow = snapshot.externalCashFlow,
                    netContributions = snapshot.netContributions,
                    cumulativeDividends = snapshot.cumulativeDividends,
                    cumulativeIncome = snapshot.cumulativeIncome,
                    holdsUnits = snapshot.holdsUnits,
                    valueBeforeFlow = snapshot.valueBeforeFlow,
                    growthValue = snapshot.growthValue,
                    owes = snapshot.owes,
                    isUnpaid = snapshot.isUnpaid,
                    charted = snapshot.charted,
                    measuredValue = snapshot.measuredValue,
                    leftOut = snapshot.leftOut,
                    alsoLeftOut = key.alsoLeftOut,
                    assetIds = snapshot.assetIds.joinToString(","),
                    createdAt = LocalDateTime.now(dateUtils.zoneId)
                )
            }
        repository.saveAll(toSave)
        log.trace("Cache store: {}, snapshots={}", key, snapshots.size)
    }

    @Transactional
    override fun invalidateFrom(
        portfolioId: String,
        fromDate: LocalDate
    ) {
        repository.deleteByPortfolioIdAndValuationDateGreaterThanEqual(portfolioId, fromDate)
        log.trace("Cache invalidate: portfolio={}, from={}", portfolioId, fromDate)
    }

    @Transactional
    override fun invalidateOnDate(date: LocalDate) {
        repository.deleteByValuationDate(date)
        log.trace("Cache invalidate: date={}", date)
    }

    @Transactional
    override fun invalidateFromDate(fromDate: LocalDate) {
        repository.deleteByValuationDateGreaterThanEqual(fromDate)
        log.trace("Cache invalidate: from={}", fromDate)
    }

    @Transactional
    override fun invalidatePortfolio(portfolioId: String) {
        repository.deleteByPortfolioId(portfolioId)
        log.trace("Cache invalidate: portfolio={}", portfolioId)
    }

    override fun isAvailable(): Boolean = true

    private fun PerformanceSnapshotEntity.toCachedSnapshot() =
        CachedSnapshot(
            valuationDate = valuationDate,
            marketValue = marketValue,
            externalCashFlow = externalCashFlow,
            netContributions = netContributions,
            cumulativeDividends = cumulativeDividends,
            cumulativeIncome = cumulativeIncome,
            holdsUnits = holdsUnits,
            valueBeforeFlow = valueBeforeFlow,
            growthValue = growthValue,
            owes = owes,
            isUnpaid = isUnpaid,
            charted = charted,
            measuredValue = measuredValue,
            leftOut = leftOut,
            assetIds = if (assetIds.isEmpty()) emptySet() else assetIds.split(",").toSet()
        )
}