package com.beancounter.position.performance.cache

import com.beancounter.common.model.LeftOut
import com.beancounter.position.performance.ChartedAsset
import com.beancounter.position.performance.HeldTime
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType
import org.springframework.test.context.ActiveProfiles
import java.math.BigDecimal
import java.time.LocalDate

@DataJpaTest(
    includeFilters = [
        ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE,
            classes = [JpaPerformanceCacheService::class]
        )
    ],
    properties = [
        "spring.main.allow-bean-definition-overriding=true"
    ]
)
@ActiveProfiles("test")
class JpaPerformanceCacheServiceTest {
    @Autowired
    private lateinit var cacheService: JpaPerformanceCacheService

    private fun usd(portfolioId: String) = SeriesKey(portfolioId, "USD")

    @Autowired
    private lateinit var repository: PerformanceSnapshotRepository

    private val portfolioId = "test-portfolio"
    private val date1 = LocalDate.of(2024, 1, 1)
    private val date2 = LocalDate.of(2024, 2, 1)
    private val date3 = LocalDate.of(2024, 3, 1)

    @BeforeEach
    fun cleanup() {
        repository.deleteAll()
    }

    @Test
    fun `store and retrieve snapshots`() {
        val snapshots =
            listOf(
                CachedSnapshot(
                    valuationDate = date1,
                    marketValue = BigDecimal("10000.00"),
                    externalCashFlow = BigDecimal("5000.00"),
                    netContributions = BigDecimal("5000.00"),
                    cumulativeDividends = BigDecimal.ZERO
                ),
                CachedSnapshot(
                    valuationDate = date2,
                    marketValue = BigDecimal("11000.00"),
                    externalCashFlow = BigDecimal.ZERO,
                    netContributions = BigDecimal("5000.00"),
                    cumulativeDividends = BigDecimal("200.00"),
                    cumulativeIncome = BigDecimal("250.00")
                )
            )

        cacheService.storeSnapshots(usd(portfolioId), snapshots)
        val result = cacheService.findSnapshots(usd(portfolioId), listOf(date1, date2))

        assertThat(result).hasSize(2)
        val byDate = result.associateBy { it.valuationDate }
        assertThat(byDate[date1]?.marketValue).isEqualByComparingTo(BigDecimal("10000.00"))
        assertThat(byDate[date2]?.cumulativeDividends).isEqualByComparingTo(BigDecimal("200.00"))
        assertThat(byDate[date2]?.cumulativeIncome).isEqualByComparingTo(BigDecimal("250.00"))
    }

    @Test
    fun `should keep a day whose value is not known as not known`() {
        val unknown =
            CachedSnapshot(
                valuationDate = date1,
                marketValue = null,
                externalCashFlow = BigDecimal.ZERO,
                netContributions = BigDecimal.ZERO,
                cumulativeDividends = BigDecimal.ZERO,
                holdsUnits = true
            )

        cacheService.storeSnapshots(usd(portfolioId), listOf(unknown))

        assertThat(cacheService.findAllSnapshots(usd(portfolioId)).single().marketValue).isNull()
    }

    @Test
    fun `should keep what growth leaves out of a day's value, and name it`() {
        val named = LeftOut("pension-id", "PENSION", "Pension", LeftOut.Reason.NO_COST)
        val snapshot =
            CachedSnapshot(
                valuationDate = date1,
                marketValue = BigDecimal("1200"),
                externalCashFlow = BigDecimal.ZERO,
                netContributions = BigDecimal.ZERO,
                cumulativeDividends = BigDecimal.ZERO,
                measuredValue = BigDecimal("200"),
                assets = listOf(ChartedAsset(named, date1))
            )

        // Stored twice, as a later chart does over an earlier one.
        repeat(2) { cacheService.storeSnapshots(usd(portfolioId), listOf(snapshot)) }

        val kept = cacheService.findAllSnapshots(usd(portfolioId)).single()
        assertThat(kept.marketValue).isEqualByComparingTo("1200")
        assertThat(kept.measuredValue).isEqualByComparingTo("200")
        assertThat(kept.assets.map { it.asset }).containsExactly(named)
    }

    @Test
    fun `should keep a series that also leaves out another portfolio's holding apart from the portfolio's own`() {
        val name = { id: String -> LeftOut(id, id, id, LeftOut.Reason.NO_COST) }
        val held = HeldTime(from = date1.minusDays(9), to = date1, unknown = listOf(date1.minusDays(3)))
        val assets =
            listOf(
                ChartedAsset(name("shares-id"), date1.minusDays(10), listOf(held, HeldTime(from = date1))),
                ChartedAsset(name("cash-id"), date1.minusDays(9), isCash = true)
            )
        val own =
            CachedSnapshot(
                valuationDate = date1,
                marketValue = BigDecimal("1200"),
                externalCashFlow = BigDecimal.ZERO,
                netContributions = BigDecimal.ZERO,
                cumulativeDividends = BigDecimal.ZERO,
                assets = assets,
                isPaidInto = true,
                isPaidFromOutside = true,
                transfers = setOf("trade-1", "trade-2")
            )
        val combined = usd(portfolioId).copy(alsoLeftOut = "of-the-other")

        cacheService.storeSnapshots(usd(portfolioId), listOf(own))
        cacheService.storeSnapshots(combined, listOf(own.copy(measuredValue = BigDecimal("200"))))

        val kept = cacheService.findAllSnapshots(usd(portfolioId)).single()
        assertThat(kept.measuredValue).isEqualByComparingTo("1200")
        assertThat(kept.assets).isEqualTo(assets)
        assertThat(listOf(kept.isPaidInto, kept.isPaidFromOutside)).containsOnly(true)
        assertThat(kept.transfers).containsExactlyInAnyOrder("trade-1", "trade-2")
        assertThat(cacheService.findAllSnapshots(combined).single().measuredValue).isEqualByComparingTo("200")
    }

    @Test
    fun `find returns empty for missing dates`() {
        val result = cacheService.findSnapshots(usd(portfolioId), listOf(date1))
        assertThat(result).isEmpty()
    }

    @Test
    fun `invalidateFrom deletes snapshots on or after date`() {
        val snapshots =
            listOf(
                CachedSnapshot(date1, BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
                CachedSnapshot(date2, BigDecimal("200"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
                CachedSnapshot(date3, BigDecimal("300"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO)
            )
        cacheService.storeSnapshots(usd(portfolioId), snapshots)

        cacheService.invalidateFrom(portfolioId, date2)

        val remaining = cacheService.findSnapshots(usd(portfolioId), listOf(date1, date2, date3))
        assertThat(remaining).hasSize(1)
        assertThat(remaining[0].valuationDate).isEqualTo(date1)
    }

    @Test
    fun `invalidateOnDate deletes all portfolios for that date`() {
        cacheService.storeSnapshots(
            usd("pf-1"),
            listOf(CachedSnapshot(date1, BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO))
        )
        cacheService.storeSnapshots(
            usd("pf-2"),
            listOf(CachedSnapshot(date1, BigDecimal("200"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO))
        )

        cacheService.invalidateOnDate(date1)

        assertThat(cacheService.findSnapshots(usd("pf-1"), listOf(date1))).isEmpty()
        assertThat(cacheService.findSnapshots(usd("pf-2"), listOf(date1))).isEmpty()
    }

    @Test
    fun `invalidateFromDate deletes all rows on-or-after the date across portfolios`() {
        cacheService.storeSnapshots(
            usd("pf-1"),
            listOf(
                CachedSnapshot(date1, BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
                CachedSnapshot(date2, BigDecimal("110"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO)
            )
        )
        cacheService.storeSnapshots(
            usd("pf-2"),
            listOf(
                CachedSnapshot(date1, BigDecimal("200"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
                CachedSnapshot(date2, BigDecimal("220"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO)
            )
        )

        // Wipe everything from date2 onward in both portfolios; date1 must survive.
        cacheService.invalidateFromDate(date2)

        val remainingPf1 = cacheService.findSnapshots(usd("pf-1"), listOf(date1, date2))
        val remainingPf2 = cacheService.findSnapshots(usd("pf-2"), listOf(date1, date2))
        assertThat(remainingPf1).hasSize(1)
        assertThat(remainingPf1[0].valuationDate).isEqualTo(date1)
        assertThat(remainingPf2).hasSize(1)
        assertThat(remainingPf2[0].valuationDate).isEqualTo(date1)
    }

    @Test
    fun `invalidatePortfolio deletes all dates for that portfolio`() {
        cacheService.storeSnapshots(
            usd(portfolioId),
            listOf(
                CachedSnapshot(date1, BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO),
                CachedSnapshot(date2, BigDecimal("200"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO)
            )
        )

        cacheService.invalidatePortfolio(portfolioId)

        assertThat(cacheService.findSnapshots(usd(portfolioId), listOf(date1, date2))).isEmpty()
    }

    @Test
    fun `isAvailable returns true`() {
        assertThat(cacheService.isAvailable()).isTrue()
    }

    @Test
    fun `storeSnapshots upserts existing rows without violating unique constraint`() {
        // Regression for POSITION-2Q: storing the same (portfolio, date) twice
        // must update in place, not throw on uk_portfolio_date.
        val first =
            CachedSnapshot(
                valuationDate = date1,
                marketValue = BigDecimal("100.00"),
                externalCashFlow = BigDecimal.ZERO,
                netContributions = BigDecimal.ZERO,
                cumulativeDividends = BigDecimal.ZERO
            )
        cacheService.storeSnapshots(usd(portfolioId), listOf(first))

        val updated =
            CachedSnapshot(
                valuationDate = date1,
                marketValue = BigDecimal("250.00"),
                externalCashFlow = BigDecimal("10.00"),
                netContributions = BigDecimal("5.00"),
                cumulativeDividends = BigDecimal("1.00"),
                holdsUnits = true,
                leftOutHeld = setOf("house", "boat"),
                valueBeforeFlow = BigDecimal("240.00"),
                growthValue = BigDecimal("251.00")
            )
        cacheService.storeSnapshots(usd(portfolioId), listOf(updated))

        val result = cacheService.findSnapshots(usd(portfolioId), listOf(date1))
        assertThat(result).hasSize(1)
        assertThat(result[0].marketValue).isEqualByComparingTo(BigDecimal("250.00"))
        assertThat(result[0].externalCashFlow).isEqualByComparingTo(BigDecimal("10.00"))
        assertThat(result[0].cumulativeDividends).isEqualByComparingTo(BigDecimal("1.00"))
        assertThat(result[0].holdsUnits).isTrue()
        assertThat(result[0].leftOutHeld).containsExactlyInAnyOrder("house", "boat")
        assertThat(result[0].valueBeforeFlow).isEqualByComparingTo(BigDecimal("240.00"))
        assertThat(result[0].growthValue).isEqualByComparingTo(BigDecimal("251.00"))
    }

    @Test
    fun `storeSnapshots replaces the portfolio series so no earlier pass survives`() {
        // A recompute is one self-consistent series. Rows from an earlier pass on
        // other dates (another window's date grid, or older TWR rules) must not
        // survive, or the cached series jumps between the two passes' values.
        cacheService.storeSnapshots(usd(portfolioId), listOf(snapshot(date1, "500.00"), snapshot(date2, "600.00")))
        cacheService.storeSnapshots(usd("other-portfolio"), listOf(snapshot(date1, "900.00")))

        cacheService.storeSnapshots(usd(portfolioId), listOf(snapshot(date2, "300.00"), snapshot(date3, "310.00")))

        val series = cacheService.findAllSnapshots(usd(portfolioId))
        assertThat(series.map { it.valuationDate }).containsExactly(date2, date3)
        assertThat(series[0].marketValue).isEqualByComparingTo(BigDecimal("300.00"))
        assertThat(cacheService.findAllSnapshots(usd("other-portfolio"))).hasSize(1)
    }

    @Test
    fun `storeSnapshots keeps the cached series when given nothing to store`() {
        cacheService.storeSnapshots(usd(portfolioId), listOf(snapshot(date1, "500.00"), snapshot(date2, "600.00")))

        cacheService.storeSnapshots(usd(portfolioId), emptyList())

        assertThat(
            cacheService.findAllSnapshots(usd(portfolioId)).map { it.valuationDate }
        ).containsExactly(date1, date2)
    }

    private fun snapshot(
        date: LocalDate,
        marketValue: String
    ) = CachedSnapshot(
        valuationDate = date,
        marketValue = BigDecimal(marketValue),
        externalCashFlow = BigDecimal.ZERO,
        netContributions = BigDecimal.ZERO,
        cumulativeDividends = BigDecimal.ZERO
    )

    private fun PerformanceCacheService.findSnapshots(
        key: SeriesKey,
        dates: List<LocalDate>
    ) = findAllSnapshots(key).filter { it.valuationDate in dates }
}