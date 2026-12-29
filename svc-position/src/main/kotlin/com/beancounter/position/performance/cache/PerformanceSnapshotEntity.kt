package com.beancounter.position.performance.cache

import com.beancounter.common.contracts.IncomeApart
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.LeftOutConverter
import com.beancounter.common.utils.KeyGenUtils
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

// Enough that growth worked out from a cached series is the growth of a fresh one.
private const val SNAPSHOT_PRECISION = 38
private const val SNAPSHOT_SCALE = 12

@Entity
@Table(
    name = "performance_snapshot",
    uniqueConstraints = [
        UniqueConstraint(
            name = "uk_portfolio_date",
            columnNames = ["portfolio_id", "currency", "also_left_out", "valuation_date"]
        )
    ]
)
data class PerformanceSnapshotEntity(
    @Id
    val id: String = KeyGenUtils().id,
    @Column(name = "portfolio_id", nullable = false, length = 36)
    val portfolioId: String,
    @Column(name = "currency", nullable = false, length = 3)
    val currency: String,
    @Column(name = "valuation_date", nullable = false)
    val valuationDate: LocalDate,
    @Column(name = "market_value", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val marketValue: BigDecimal?,
    @Column(name = "external_cash_flow", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val externalCashFlow: BigDecimal? = BigDecimal.ZERO,
    @Column(name = "net_contributions", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val netContributions: BigDecimal? = BigDecimal.ZERO,
    @Column(name = "cumulative_dividends", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val cumulativeDividends: BigDecimal? = BigDecimal.ZERO,
    @Column(name = "cumulative_income", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val cumulativeIncome: BigDecimal? = BigDecimal.ZERO,
    @Column(name = "holds_units", nullable = false)
    val holdsUnits: Boolean = false,
    @Column(name = "value_before_flow", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val valueBeforeFlow: BigDecimal? = null,
    @Column(name = "growth_value", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val growthValue: BigDecimal? = null,
    @Column(name = "owes", nullable = false)
    val owes: Boolean = false,
    @Column(name = "is_unpaid", nullable = false)
    val isUnpaid: Boolean = false,
    @Column(name = "charted", nullable = false)
    val charted: Boolean = true,
    @Column(name = "measured_value", precision = SNAPSHOT_PRECISION, scale = SNAPSHOT_SCALE)
    val measuredValue: BigDecimal? = null,
    @Convert(converter = LeftOutConverter::class)
    @Column(name = "left_out", nullable = false, columnDefinition = "TEXT")
    val leftOut: List<LeftOut> = emptyList(),
    @Convert(converter = IncomeApartConverter::class)
    @Column(name = "income_apart", nullable = false, columnDefinition = "TEXT")
    val incomeApart: List<IncomeApart> = emptyList(),
    @Column(name = "also_left_out", nullable = false, length = 36)
    val alsoLeftOut: String = "",
    @Column(name = "asset_ids", nullable = false, columnDefinition = "TEXT")
    val assetIds: String = "",
    @Column(name = "cash_ids", nullable = false, columnDefinition = "TEXT")
    val cashIds: String = "",
    @Column(name = "unrated_transfers", nullable = false, columnDefinition = "TEXT")
    val unratedTransfers: String = "",
    // No default: this is a JPA entity with no DI, so it cannot resolve "now" in the
    // configured beancounter.zone itself. The one caller (JpaPerformanceCacheService)
    // passes an explicit LocalDateTime.now(dateUtils.zoneId).
    @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime
)