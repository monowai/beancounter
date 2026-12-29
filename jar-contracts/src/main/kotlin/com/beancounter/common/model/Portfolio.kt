package com.beancounter.common.model

import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/**
 * Portfolio that owns transactions on behalf of a systemUser
 *
 * @author mikeh
 * @since 2019-01-28
 */
@Entity
@Table(uniqueConstraints = [UniqueConstraint(columnNames = ["code", "owner_id"])])
data class Portfolio(
    @Id val id: String,
    val code: String = id,
    val name: String = code,
    val active: Boolean = true,
    @Column(
        precision = 15,
        scale = 6
    )
    val marketValue: BigDecimal = BigDecimal.ZERO,
    @Column(
        precision = 15,
        scale = 6
    )
    val irr: BigDecimal? = null,
    @Column(
        precision = 15,
        scale = 4
    )
    val gainOnDay: BigDecimal? = null,
    @JdbcTypeCode(SqlTypes.JSON)
    val assetClassification: Map<String, BigDecimal>? = null,
    val valuedAt: LocalDate? = null,
    val lastUpdated: Instant? = null,
    @ManyToOne val currency: Currency = Currency("USD"),
    @ManyToOne val base: Currency = currency,
    @ManyToOne var owner: SystemUser = SystemUser(id),
    // Funding portfolio used by auto-settle to emit compensating cash
    // transfers for cash-impacting trades (BUY/SELL/DIVI/...). Overrides the
    // per-user default on SystemUser.cashPortfolioId. null disables auto-settle.
    @Column(name = "cash_portfolio_id")
    var cashPortfolioId: String? = null,
    // The owner's broker preselected for imports and new trades. Cleared when that broker is deleted.
    @Column(name = "default_broker_id")
    var defaultBrokerId: String? = null,
    // What gainOnDay is the change of, in base currency: the market value without balances stated again that
    // day. Null when it was not stored with the change.
    @Column(
        precision = 15,
        scale = 4
    )
    val gainOnDayValue: BigDecimal? = null,
    // The holdings that the figures of the last valuation leave out, and why. Null when it left out none.
    @Convert(converter = LeftOutConverter::class)
    @Column(name = "left_out", columnDefinition = "TEXT")
    val leftOut: List<LeftOut>? = null
)