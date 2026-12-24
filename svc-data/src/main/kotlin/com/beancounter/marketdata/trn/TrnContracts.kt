package com.beancounter.marketdata.trn

import com.beancounter.common.model.TrnType
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Request to settle proposed transactions.
 */
data class SettleTransactionsRequest(
    val trnIds: List<String>
)

/**
 * Request to create weighted PROPOSED SELL transactions from the broker
 * reconciliation view — one per portfolio holding [assetId] at the broker,
 * sized as [weight] * that portfolio's split-adjusted broker holding.
 */
data class BrokerProposalRequest(
    val assetId: String,
    val trnType: TrnType = TrnType.SELL,
    val weight: BigDecimal,
    val price: BigDecimal,
    val tradeDate: LocalDate? = null
)

/**
 * Individual transaction in broker holdings report.
 */
data class BrokerHoldingTransaction(
    val id: String,
    val portfolioId: String,
    val portfolioCode: String,
    val tradeDate: String,
    val trnType: String,
    val quantity: BigDecimal,
    val price: BigDecimal,
    val tradeAmount: BigDecimal
)

data class BrokerPortfolioGroup(
    val portfolioId: String,
    val portfolioCode: String,
    val quantity: BigDecimal,
    val transactions: List<BrokerHoldingTransaction>
)

data class BrokerHoldingPosition(
    val assetId: String,
    val assetCode: String,
    val assetName: String?,
    val market: String,
    val quantity: BigDecimal,
    // Trade-size granularity from the asset's accounting type: quantities trade
    // in whole multiples of this lot; 0 means fractional quantities are allowed.
    val boardLot: Int = 1,
    val portfolioGroups: List<BrokerPortfolioGroup>
)

data class BrokerHoldingsResponse(
    val brokerId: String,
    val brokerName: String,
    val holdings: List<BrokerHoldingPosition>
)

/**
 * A single asset's holding at one broker — the reverse view of
 * [BrokerHoldingsResponse] used by the frontend's WeightedSellDialog to pick
 * which broker(s) to sell an asset from.
 */
data class AssetBrokerHolding(
    val brokerId: String,
    val brokerName: String,
    val holding: BrokerHoldingPosition
)

data class AssetBrokerHoldingsResponse(
    val data: List<AssetBrokerHolding> = emptyList()
)

/**
 * Response for the rolling investment window summary.
 * [startDate]..[endDate] describe the trailing window the total covers.
 */
data class MonthlyInvestmentResponse(
    val startDate: LocalDate,
    val endDate: LocalDate,
    val totalInvested: BigDecimal,
    val currency: String? = null
)

/**
 * Transaction summary for a rolling time period.
 */
data class TransactionSummary(
    val totalPurchases: BigDecimal,
    val totalSales: BigDecimal,
    val netInvestment: BigDecimal,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val currency: String
)

data class TransactionSummaryResponse(
    val data: TransactionSummary
)

/**
 * Response for monthly income report. [averageIncome] is [totalIncome] spread over
 * every month of the period, paid or not.
 */
data class MonthlyIncomeResponse(
    val startMonth: String,
    val endMonth: String,
    val currency: String,
    val totalIncome: BigDecimal,
    val averageIncome: BigDecimal,
    val groupBy: String,
    val months: List<MonthlyIncomeData>,
    val groups: List<IncomeGroupData>
)

data class MonthlyIncomeData(
    val yearMonth: String,
    val income: BigDecimal
)

/** [percentage] is this asset's part of its group's income, 0 to 100. */
data class IncomeContributor(
    val assetId: String,
    val assetCode: String,
    val assetName: String?,
    var totalIncome: BigDecimal,
    val percentage: BigDecimal = BigDecimal.ZERO
)

/** [percentage] is this group's part of the report's total income, 0 to 100. */
data class IncomeGroupData(
    val groupKey: String,
    val totalIncome: BigDecimal,
    val percentage: BigDecimal,
    val monthlyData: List<MonthlyIncomeData>,
    val topContributors: List<IncomeContributor>
)

/**
 * Lightweight asset metadata for income reporting.
 * Contains only the fields needed for grouping and display.
 */
data class AssetMetaData(
    val assetId: String,
    val code: String,
    val name: String?,
    val category: String,
    val marketCode: String,
    val sector: String?
)