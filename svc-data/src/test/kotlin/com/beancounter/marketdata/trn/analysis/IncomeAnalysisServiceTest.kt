package com.beancounter.marketdata.trn.analysis

import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.GlobalExceptionHandler
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.classification.ClassificationService
import com.beancounter.marketdata.fx.FxRateService
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.MonthlyIncomeResponse
import com.beancounter.marketdata.trn.TrnRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

class IncomeAnalysisServiceTest {
    private val trnRepository = mock<TrnRepository>()
    private val fxRateService = mock<FxRateService>()
    private val assetRepository = mock<AssetRepository>()

    private val service =
        IncomeAnalysisService(
            trnRepository,
            mock<SystemUserService>(),
            assetRepository,
            mock<ClassificationService>(),
            mock<PortfolioService>(),
            TradeAmountFx(fxRateService)
        )

    private val usd = Currency("USD")
    private val sgd = Currency("SGD")
    private val eur = Currency("EUR")
    private val portfolio = Portfolio(id = "pf", currency = sgd, base = usd)
    private val endMonth = YearMonth.of(2026, 10)

    @BeforeEach
    fun assetsResolve() {
        whenever(assetRepository.findAllById(any<Iterable<String>>())).thenReturn(emptyList())
    }

    private fun income(
        amount: String,
        currency: Currency,
        portfolioRate: String = "1",
        baseRate: String = "1",
        code: String = "ABC",
        tradeDate: LocalDate = LocalDate.of(2026, 10, 15)
    ) = Trn(
        trnType = TrnType.DIVI,
        asset = getTestAsset(Market("US"), code),
        tradeAmount = BigDecimal(amount),
        tradeCurrency = currency,
        tradePortfolioRate = BigDecimal(portfolioRate),
        tradeBaseRate = BigDecimal(baseRate),
        portfolio = portfolio,
        tradeDate = tradeDate
    )

    private fun held(vararg trns: Trn) {
        whenever(
            trnRepository.findIncomeByPortfoliosAndDateRange(any(), any(), any(), any())
        ).thenAnswer { call ->
            val dates = call.getArgument<LocalDate>(1)..call.getArgument<LocalDate>(2)
            trns.filter { it.tradeDate in dates }
        }
    }

    private fun todayRate(
        from: Currency,
        to: Currency,
        rate: String
    ) {
        whenever(fxRateService.getRates(any<FxRequest>(), eq(""))).thenReturn(
            FxResponse(
                FxPairResults(
                    mapOf(IsoCurrencyPair(from.code, to.code) to FxRate(from, to, BigDecimal(rate)))
                )
            )
        )
    }

    private fun report(
        currency: String,
        months: Int = 1,
        groupBy: String = "assetClass"
    ) = service.getMonthlyIncome(IncomePeriod.ending(endMonth.atEndOfMonth(), months), listOf("pf"), groupBy, currency)

    @Test
    fun `should convert with the rate recorded on the trn when asked for portfolio currency`() {
        held(
            income("100", usd, portfolioRate = "1.30"),
            income("50", sgd)
        )

        val result = report("SGD")

        assertThat(result.currency).isEqualTo("SGD")
        assertThat(result.totalIncome).isEqualByComparingTo("180")
        assertThat(result.months.single().income).isEqualByComparingTo("180")
    }

    @Test
    fun `should convert with the recorded base rate when asked for portfolio base`() {
        held(income("100", sgd, portfolioRate = "1", baseRate = "0.75"))

        assertThat(report("USD").totalIncome).isEqualByComparingTo("75")
    }

    @Test
    fun `should convert every level of the report`() {
        held(income("100", usd, portfolioRate = "1.30"))

        val group = report("SGD").groups.single()

        assertThat(group.totalIncome).isEqualByComparingTo("130")
        assertThat(group.monthlyData.single().income).isEqualByComparingTo("130")
        assertThat(group.topContributors.single().totalIncome).isEqualByComparingTo("130")
    }

    @Test
    fun `should fall back to todays rate for a currency the portfolio does not record`() {
        held(income("100", usd, portfolioRate = "1.30", baseRate = "1"))
        todayRate(usd, eur, "0.90")

        assertThat(report("EUR").totalIncome).isEqualByComparingTo("90")
    }

    @ParameterizedTest
    @ValueSource(strings = ["1", "0"])
    fun `should use todays rate when the recorded rate was never stamped`(unstamped: String) {
        held(income("100", usd, portfolioRate = unstamped))
        todayRate(usd, sgd, "1.25")

        assertThat(report("SGD").totalIncome).isEqualByComparingTo("125")
    }

    @Test
    fun `should refuse to total income it cannot convert`() {
        held(income("100", usd))
        whenever(fxRateService.getRates(any<FxRequest>(), eq(""))).thenReturn(FxResponse(FxPairResults()))

        assertThatThrownBy { report("EUR") }
            .isInstanceOf(BusinessException::class.java)
            .hasMessageContaining("USD")
            .hasMessageContaining("EUR")
    }

    @Test
    fun `should not fetch rates when recorded rates cover everything`() {
        held(income("100", usd, portfolioRate = "1.30"))

        assertThat(report("SGD").totalIncome).isEqualByComparingTo("130")
        verifyNoInteractions(fxRateService)
    }

    @Test
    fun `should report an empty period in the requested currency`() {
        held()

        val result = report("SGD")

        assertThat(result.currency).isEqualTo("SGD")
        assertThat(result.totalIncome).isEqualByComparingTo("0")
        assertThat(result.averageIncome).isEqualByComparingTo("0")
    }

    @Test
    fun `should average income over every month of the period, paid or not`() {
        held(income("100", sgd))

        val result = report("SGD", months = 12)

        assertThat(result.totalIncome).isEqualByComparingTo("100")
        assertThat(result.averageIncome).isEqualByComparingTo("8.33")
    }

    private fun ask(
        today: LocalDate,
        window: String
    ): ResultActions {
        val dateUtils = mock<DateUtils>()
        whenever(dateUtils.date).thenReturn(today)
        return MockMvcBuilders
            .standaloneSetup(TrnAnalysisController(mock<TrnAnalysisService>(), service, dateUtils))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
            .perform(get("/trns/income/monthly?portfolioIds=pf&currency=SGD$window"))
    }

    private fun askedOn(
        today: LocalDate,
        window: String
    ): MonthlyIncomeResponse {
        val body =
            ask(today, window)
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString
        return objectMapper.readValue(body, MonthlyIncomeResponse::class.java)
    }

    @ParameterizedTest
    @ValueSource(strings = ["months=0", "months=-1", "months=601", "months=abc", "endMonth=2024-13", "endMonth=June"])
    fun `should reject a window that is not one`(window: String) {
        ask(LocalDate.of(2026, 10, 20), "&$window").andExpect(status().isBadRequest)
    }

    @Test
    fun `should end the report at the month asked for`() {
        held(income("10", sgd, tradeDate = LocalDate.of(2024, 2, 29)))

        val result = askedOn(LocalDate.of(2026, 10, 20), "&months=2&endMonth=2024-02")

        assertThat(result.startDate).isEqualTo("2024-01-01")
        assertThat(result.endDate).isEqualTo("2024-02-29")
        assertThat(result.totalIncome).isEqualByComparingTo("10")
    }

    @Test
    fun `should count twelve months back from today when asked to date`() {
        held(
            income("1", sgd, tradeDate = LocalDate.of(2025, 10, 20)),
            income("10", sgd, tradeDate = LocalDate.of(2025, 10, 21)),
            income("110", sgd, tradeDate = LocalDate.of(2026, 10, 20)),
            income("1000", sgd, tradeDate = LocalDate.of(2026, 10, 21))
        )

        val result = askedOn(LocalDate.of(2026, 10, 20), "&toDate=true")

        assertThat(result.startDate).isEqualTo("2025-10-21")
        assertThat(result.endDate).isEqualTo("2026-10-20")
        assertThat(result.totalIncome).isEqualByComparingTo("120")
        // Thirteen calendar months are touched, but it is still twelve months of income.
        assertThat(result.averageIncome).isEqualByComparingTo("10")
        assertThat(result.months).hasSize(13)
        assertThat(result.months.first().income).isEqualByComparingTo("10")
        assertThat(result.months.last().income).isEqualByComparingTo("110")
    }

    @Test
    fun `should report whole calendar months unless asked to date`() {
        held(
            income("10", sgd, tradeDate = LocalDate.of(2025, 10, 31)),
            income("120", sgd, tradeDate = LocalDate.of(2026, 10, 31))
        )

        val result = askedOn(LocalDate.of(2026, 10, 20), "")

        assertThat(result.startDate).isEqualTo("2025-11-01")
        assertThat(result.endDate).isEqualTo("2026-10-31")
        assertThat(result.totalIncome).isEqualByComparingTo("120")
        assertThat(result.months).hasSize(12)
    }

    @ParameterizedTest
    @CsvSource("2026-12-31, 2026-07-01", "2026-06-30, 2026-01-01", "2026-02-28, 2025-09-01")
    fun `should cover whole months when today ends one`(
        today: LocalDate,
        start: LocalDate
    ) {
        val period = IncomePeriod.ending(today, 6)

        assertThat(period.start).isEqualTo(start)
        assertThat(period.calendarMonths).hasSize(6)
    }

    @Test
    fun `should give each group its percentage of the total and each contributor its percentage of the group`() {
        held(
            income("50", sgd, code = "AAA"),
            income("25", sgd, code = "BBB"),
            income("130", usd, code = "CCC")
        )
        todayRate(usd, sgd, "1.25")

        val groups =
            report("SGD", groupBy = "currency").groups

        assertThat(groups.map { it.groupKey }).containsExactly("USD", "SGD")
        assertThat(groups[0].percentage).isEqualByComparingTo("68.42")
        assertThat(groups[1].percentage).isEqualByComparingTo("31.58")
        assertThat(groups[1].topContributors.map { it.percentage })
            .usingElementComparator(BigDecimal::compareTo)
            .containsExactly(BigDecimal("66.67"), BigDecimal("33.33"))
    }

    @Test
    fun `should add up the payers past the ten named so a group reconciles`() {
        held(*(1..12).map { income("$it", sgd, code = "A$it") }.toTypedArray())

        val group = report("SGD").groups.single()

        val others = checkNotNull(group.otherContributors)
        assertThat(others.count).isEqualTo(2)
        assertThat(others.totalIncome).isEqualByComparingTo("3")
        assertThat(others.percentage).isEqualByComparingTo("3.85")
        assertThat(group.topContributors.sumOf { it.totalIncome } + others.totalIncome)
            .isEqualByComparingTo(group.totalIncome)
    }

    @Test
    fun `should have no other payers when a group names them all`() {
        held(*(1..10).map { income("$it", sgd, code = "A$it") }.toTypedArray())

        assertThat(report("SGD").groups.single().otherContributors).isNull()
    }

    @Test
    fun `should give no percentages when income nets to nothing`() {
        held(
            income("40", sgd, code = "AAA"),
            income("-40", sgd, code = "BBB")
        )

        val group = report("SGD").groups.single()

        assertThat(group.percentage).isEqualByComparingTo("0")
        assertThat(group.topContributors.map { it.percentage })
            .usingElementComparator(BigDecimal::compareTo)
            .containsExactly(BigDecimal.ZERO, BigDecimal.ZERO)
    }

    @Test
    fun `should name a private asset by its code without the owner prefix`() {
        val asset = getTestAsset(Market("PRIVATE"), "owner-id-0001.FLAT")
        whenever(assetRepository.findAllById(any<Iterable<String>>())).thenReturn(listOf(asset))
        held(income("100", sgd).copy(asset = asset))

        val contributor =
            report("SGD")
                .groups
                .single()
                .topContributors
                .single()

        assertThat(contributor.assetCode).isEqualTo("FLAT")
    }
}