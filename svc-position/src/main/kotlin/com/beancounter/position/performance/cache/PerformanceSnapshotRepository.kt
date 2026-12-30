package com.beancounter.position.performance.cache

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.LocalDate

interface PerformanceSnapshotRepository : JpaRepository<PerformanceSnapshotEntity, String> {
    fun findByPortfolioIdAndCurrencyAndAlsoLeftOutOrderByValuationDate(
        portfolioId: String,
        currency: String,
        alsoLeftOut: String
    ): List<PerformanceSnapshotEntity>

    fun findByPortfolioIdAndCurrencyAndAlsoLeftOutAndValuationDateIn(
        portfolioId: String,
        currency: String,
        alsoLeftOut: String,
        dates: Collection<LocalDate>
    ): List<PerformanceSnapshotEntity>

    @Modifying
    @Query(
        "DELETE FROM PerformanceSnapshotEntity e " +
            "WHERE e.portfolioId = :portfolioId AND e.valuationDate >= :fromDate"
    )
    fun deleteByPortfolioIdAndValuationDateGreaterThanEqual(
        portfolioId: String,
        fromDate: LocalDate
    )

    @Modifying
    fun deleteByPortfolioIdAndValuationDateIn(
        portfolioId: String,
        dates: Collection<LocalDate>
    )

    @Modifying
    @Query(
        "DELETE FROM PerformanceSnapshotEntity e " +
            "WHERE e.portfolioId = :portfolioId AND e.currency = :currency " +
            "AND e.alsoLeftOut = :alsoLeftOut AND e.valuationDate NOT IN :dates"
    )
    fun deleteByPortfolioIdAndCurrencyAndAlsoLeftOutAndValuationDateNotIn(
        portfolioId: String,
        currency: String,
        alsoLeftOut: String,
        dates: Collection<LocalDate>
    )

    @Modifying
    fun deleteByValuationDate(date: LocalDate)

    @Modifying
    @Query("DELETE FROM PerformanceSnapshotEntity e WHERE e.valuationDate >= :fromDate")
    fun deleteByValuationDateGreaterThanEqual(fromDate: LocalDate)

    @Modifying
    fun deleteByPortfolioId(portfolioId: String)
}