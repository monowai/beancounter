package com.beancounter.common.model

import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.PortfolioUtils
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import jakarta.persistence.Column
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.Transient
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Representation of a Financial Transaction.
 *
 * @author mikeh
 * @since 2019-02-07
 */
@Entity
@Table(uniqueConstraints = [UniqueConstraint(columnNames = ["provider", "batch", "callerId"])])
data class Trn(
    @Id
    var id: String = UUID.randomUUID().toString(),
    @Enumerated(EnumType.STRING)
    val trnType: TrnType,
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd"
    )
    var tradeDate: LocalDate = DateUtils().date,
    @ManyToOne
    var asset: Asset,
    @Column(
        precision = 15,
        scale = 6
    )
    val quantity: BigDecimal = BigDecimal.ZERO,
    // In trade Currency - scale is to support Mutual Fund pricing.
    @Embedded
    var callerRef: CallerRef? = null,
    // In trade Currency
    @Column(
        precision = 15,
        scale = 6
    )
    var price: BigDecimal? = null,
    var tradeAmount: BigDecimal = quantity,
    @ManyToOne
    val tradeCurrency: Currency = asset.accountingType?.currency ?: asset.market.currency,
    @ManyToOne
    var cashAsset: Asset? = null,
    // Currency of cash settlement asset
    @ManyToOne
    var cashCurrency: Currency? = cashAsset?.market?.currency,
    // Trade Currency to cash settlement Currency
    @Column(
        precision = 10,
        scale = 6
    )
    var tradeCashRate: BigDecimal = BigDecimal.ZERO,
    // Trade CCY to portfolio reference currency
    @Column(
        precision = 10,
        scale = 6
    )
    var tradeBaseRate: BigDecimal = BigDecimal.ONE,
    // Signed Cash in settlement currency.
    @Column(
        precision = 10,
        scale = 6
    )
    var tradePortfolioRate: BigDecimal = BigDecimal.ONE,
    var cashAmount: BigDecimal = BigDecimal.ZERO,
    @ManyToOne
    var portfolio: Portfolio = PortfolioUtils.getPortfolio(),
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd"
    )
    var settleDate: LocalDate? = null,
    /**
     * When the cost was paid. Null means tradeDate. Performance runs from it, and an ADD's
     * quantity is owed dividends from it; quantity and splits follow tradeDate.
     */
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd"
    )
    @Column(name = "cost_date")
    var costDate: LocalDate? = null,
    // In trade Currency
    var fees: BigDecimal = BigDecimal.ZERO,
    // In trade Currency
    var tax: BigDecimal = BigDecimal.ZERO,
    var comments: String? = null,
    @ManyToOne
    var broker: Broker? = null,
    var version: String = VERSION,
    @Enumerated(EnumType.STRING)
    var status: TrnStatus = TrnStatus.SETTLED,
    @Column(name = "model_id", length = 36)
    var modelId: String? = null,
    /** On an automatic cash leg, the id of the trade it settles. Null on any other transaction. */
    @Column(name = "settles_trn_id")
    var settlesTrnId: String? = null,
    /**
     * The portfolio whose cash pays for this trade, or receives its proceeds. It comes before
     * [Portfolio.cashPortfolioId], also when it is the trade's own portfolio. Null leaves it to that.
     */
    @Column(name = "cash_portfolio_id")
    var cashPortfolioId: String? = null,
    @JdbcTypeCode(SqlTypes.JSON)
    var subAccounts: Map<String, BigDecimal>? = null,
    // A payslip's CPF legs only: whether its CPF was calculated or keyed. Null elsewhere.
    @Enumerated(EnumType.STRING)
    @Column(name = "cpf_source", length = 16)
    var cpfSource: CpfSource? = null,
    // Read-time only (never persisted). For POLICY/contribution BALANCE
    // snapshots (CPF, pension), the contribution PLANNED since the prior
    // snapshot. svc-data derives it from PrivateAssetConfig at query time.
    // It is no record of money paid in, so cost and gain take nothing from it.
    // Null for everything else.
    @Transient
    var contribution: BigDecimal? = null,
    /**
     * Read-time only (never persisted). Takes trade currency to the holding's own on the trade
     * date, where no stored rate does. Null when none is needed or known.
     */
    @Transient
    @get:JsonIgnore
    var tradeHoldingRate: BigDecimal? = null,
    @ManyToOne
    var createdBy: SystemUser? = null,
    // Server-generated creation timestamp. Used as the chronological
    // tie-break within a single tradeDate (e.g. cash-ladder ordering)
    // because trn ids are random UUIDs and don't sort by time.
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant = Instant.now()
) {
    companion object {
        const val VERSION: String = "4"
    }
}

/**
 * When this transaction's cost was paid: an ADD's [Trn.costDate] when it has one, otherwise
 * the trade date. Only an ADD records a holding bought before it, so any other type's cost
 * date is ignored.
 */
val Trn.costPaidOn: LocalDate
    get() = costDate?.takeIf { trnType == TrnType.ADD } ?: tradeDate

/** The currency its cash moves in: that of the account that settles it, else the trade's own. */
val Trn.settledIn: Currency
    get() = cashCurrency ?: tradeCurrency

/** Whether its cash amount was never worked out: a trade recorded without a rate stores it as zero. */
val Trn.isCashAmountMissing: Boolean
    get() =
        TrnType.isCashImpacted(trnType) && cashAsset != null && cashAmount.signum() == 0 && tradeAmount.signum() != 0

/**
 * The rate that takes this trn's trade-currency amounts into [pool]'s currency: one for TRADE, the
 * stored trade-to-base rate for BASE, the stored trade-to-portfolio rate for PORTFOLIO. Null when none
 * was stored and the currencies differ.
 */
fun Trn.rateFor(pool: Position.In): BigDecimal? =
    when (pool) {
        Position.In.TRADE -> BigDecimal.ONE
        Position.In.BASE -> stored(tradeBaseRate, portfolio.base)
        Position.In.PORTFOLIO -> stored(tradePortfolioRate, portfolio.currency)
    }

private fun Trn.stored(
    rate: BigDecimal,
    into: Currency
): BigDecimal? = rate.takeIf { it.signum() != 0 } ?: BigDecimal.ONE.takeIf { into.code == tradeCurrency.code }

/**
 * The rate that takes the cash this trn moves into [values], kept for [pool]. Cash that is already in that
 * currency needs none. An account that is paid in another currency than the trade's goes through both rates:
 * its own to the trade's, and that one's. Null when one of them is not known.
 */
fun Trn.cashRateFor(
    pool: Position.In,
    values: MoneyValues
): BigDecimal? {
    val moved = if (movesItsOwnAsset) tradeCurrency else settledIn
    return when (moved.code) {
        values.currency.code -> BigDecimal.ONE
        tradeCurrency.code -> rateFor(pool)
        else -> tradeCashRate.takeIf { it.signum() != 0 }?.let { rateFor(pool)?.divide(it, MathContext.DECIMAL64) }
    }
}

/**
 * The rate that takes this trn's trade-currency amounts into [values], the holding's [pool], on the
 * trade date. A cost or an income can be in another currency than the holding, so its TRADE view
 * needs a rate too. Null when there is none: what it adds to [values] is then not known.
 */
fun Trn.rateInto(
    pool: Position.In,
    values: MoneyValues
): BigDecimal? = if (pool == Position.In.TRADE) rateIntoCurrency(values.currency.code) else rateFor(pool)

/** The rate from trade currency into [currencyCode] this trn holds; null when it holds none. */
fun Trn.rateIntoCurrency(currencyCode: String): BigDecimal? =
    when (currencyCode) {
        tradeCurrency.code -> BigDecimal.ONE
        portfolio.base.code -> tradeBaseRate
        portfolio.currency.code -> tradePortfolioRate
        else -> tradeHoldingRate
    }?.takeIf { it.signum() != 0 }

/** Whether the holding's currency is one that no rate stored on this trn reaches. */
val Trn.needsHoldingRate: Boolean
    get() = returned?.signum() != 0 && rateIntoCurrency(Positions.holdingCurrency(this).code) == null