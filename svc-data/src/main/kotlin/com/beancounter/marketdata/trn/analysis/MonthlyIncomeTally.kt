package com.beancounter.marketdata.trn.analysis

import com.beancounter.common.model.Trn
import com.beancounter.common.utils.MathUtils.Companion.divide
import com.beancounter.common.utils.percentOf
import com.beancounter.marketdata.trn.AssetMetaData
import com.beancounter.marketdata.trn.IncomeContributor
import com.beancounter.marketdata.trn.IncomeGroupData
import com.beancounter.marketdata.trn.MonthlyIncomeData
import com.beancounter.marketdata.trn.MonthlyIncomeResponse
import com.beancounter.marketdata.trn.OtherContributors
import java.math.BigDecimal
import java.time.YearMonth

private const val TOP_CONTRIBUTORS_LIMIT = 10

/** Group key for income whose asset lacks the grouped attribute. */
internal const val UNKNOWN_GROUP = "Unknown"

/**
 * One income report in the making: monthly totals over [period], and per-group totals
 * keyed by [groupBy] ("assetClass", "sector", "currency" or "market"). Amounts arrive
 * already in [currency].
 */
class MonthlyIncomeTally(
    private val period: IncomePeriod,
    private val groupBy: String,
    private val currency: String,
    private val assetMetaData: Map<String, AssetMetaData>
) {
    private val months: List<YearMonth> = period.calendarMonths
    private val monthlyTotals = months.associateWith { BigDecimal.ZERO }.toMutableMap()
    private val groups = mutableMapOf<String, GroupAggregation>()

    private class GroupAggregation(
        val groupKey: String,
        var totalIncome: BigDecimal = BigDecimal.ZERO,
        val monthlyData: MutableList<MonthlyIncomeData>,
        val assetIncomes: MutableMap<String, BigDecimal> = mutableMapOf()
    )

    fun add(
        trn: Trn,
        amount: BigDecimal
    ) {
        val trnMonth = YearMonth.from(trn.tradeDate)
        val monthIndex = months.indexOf(trnMonth)

        monthlyTotals[trnMonth] = monthlyTotals.getOrDefault(trnMonth, BigDecimal.ZERO).add(amount)

        val assetId = trn.asset.id
        val meta = assetMetaData[assetId]
        val groupKey = groupKey(meta, trn)

        val groupAgg =
            groups.getOrPut(groupKey) {
                GroupAggregation(
                    groupKey = groupKey,
                    monthlyData = months.map { MonthlyIncomeData(it.toString(), BigDecimal.ZERO) }.toMutableList()
                )
            }
        groupAgg.totalIncome = groupAgg.totalIncome.add(amount)
        if (monthIndex >= 0) {
            val existingData = groupAgg.monthlyData[monthIndex]
            groupAgg.monthlyData[monthIndex] =
                MonthlyIncomeData(existingData.yearMonth, existingData.income.add(amount))
        }

        groupAgg.assetIncomes.merge(assetId, amount, BigDecimal::add)
    }

    fun toResponse(): MonthlyIncomeResponse {
        val totalIncome = monthlyTotals.values.fold(BigDecimal.ZERO) { acc, v -> acc.add(v) }
        val monthlyDataList = months.map { MonthlyIncomeData(it.toString(), monthlyTotals[it] ?: BigDecimal.ZERO) }

        val groupIncomeList =
            groups.values
                .map { agg ->
                    val contributors = agg.assetIncomes.entries.sortedByDescending { it.value }
                    IncomeGroupData(
                        groupKey = agg.groupKey,
                        totalIncome = agg.totalIncome,
                        percentage = percentOf(agg.totalIncome, totalIncome),
                        monthlyData = agg.monthlyData,
                        topContributors =
                            contributors
                                .take(TOP_CONTRIBUTORS_LIMIT)
                                .map { (assetId, income) -> contributor(assetId, income, agg.totalIncome) },
                        otherContributors =
                            othersOf(
                                contributors.drop(TOP_CONTRIBUTORS_LIMIT).map { it.value },
                                agg.totalIncome
                            )
                    )
                }.sortedByDescending { it.totalIncome }

        return MonthlyIncomeResponse(
            startMonth = YearMonth.from(period.start).toString(),
            endMonth = YearMonth.from(period.end).toString(),
            startDate = period.start.toString(),
            endDate = period.end.toString(),
            currency = currency,
            totalIncome = totalIncome,
            averageIncome = divide(totalIncome, period.months.toBigDecimal()),
            groupBy = groupBy,
            months = monthlyDataList,
            groups = groupIncomeList
        )
    }

    private fun contributor(
        assetId: String,
        income: BigDecimal,
        groupIncome: BigDecimal
    ): IncomeContributor {
        val meta = assetMetaData[assetId]
        return IncomeContributor(assetId, meta?.code ?: assetId, meta?.name, income, percentOf(income, groupIncome))
    }

    private fun othersOf(
        incomes: List<BigDecimal>,
        groupIncome: BigDecimal
    ): OtherContributors? {
        if (incomes.isEmpty()) return null
        val income = incomes.sumOf { it }
        return OtherContributors(incomes.size, income, percentOf(income, groupIncome))
    }

    private fun groupKey(
        meta: AssetMetaData?,
        trn: Trn
    ): String =
        when (groupBy) {
            "sector" -> meta?.sector?.ifBlank { UNKNOWN_GROUP } ?: UNKNOWN_GROUP
            "currency" -> trn.tradeCurrency.code
            "market" -> meta?.marketCode ?: UNKNOWN_GROUP
            else -> meta?.category?.ifBlank { UNKNOWN_GROUP } ?: UNKNOWN_GROUP
        }
}