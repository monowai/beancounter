package com.beancounter.marketdata.fx

import com.beancounter.common.contracts.FxRequest
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Market
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.PreviousClosePriceDate
import com.beancounter.marketdata.Constants.Companion.AUD
import com.beancounter.marketdata.Constants.Companion.NZD
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.currency.CurrencyConfig
import com.beancounter.marketdata.currency.CurrencyService
import com.beancounter.marketdata.fx.fxrates.FxProviderService
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.persistence.ConflictTolerantWriter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Tests that FxRateService falls back to the most recent cached rates
 * when both FX providers are unavailable.
 */
class FxRateFallbackTest {
    private lateinit var fxRateService: FxRateService
    private lateinit var fxRateRepository: FxRateRepository
    private val fxProviderService = mock(FxProviderService::class.java)
    private val currencyService = mock(CurrencyService::class.java)
    private val marketService = mock(MarketService::class.java)

    // Monday request, Friday's cached rates
    private val mondayDate = LocalDate.of(2024, 1, 22)
    private val fridayDate = LocalDate.of(2024, 1, 19)
    private val mondayString = "2024-01-22"

    private val fridayRates =
        listOf(
            FxRate(
                from = USD,
                to = AUD,
                rate = BigDecimal("1.53"),
                date = fridayDate,
                provider = "FRANKFURTER"
            ),
            FxRate(
                from = USD,
                to = NZD,
                rate = BigDecimal("1.62"),
                date = fridayDate,
                provider = "FRANKFURTER"
            )
        )

    @BeforeEach
    fun setUp() {
        fxRateRepository = mock(FxRateRepository::class.java)
        val currencyConfig = CurrencyConfig()
        currencyConfig.baseCurrency = USD
        `when`(currencyService.currencyConfig).thenReturn(currencyConfig)
        `when`(currencyService.getCode("NZD")).thenReturn(NZD)
        `when`(currencyService.getCode("USD")).thenReturn(USD)
        `when`(marketService.getMarket("US")).thenReturn(Market("US"))

        fxRateService =
            FxRateService(
                fxProviderService = fxProviderService,
                currencyService = currencyService,
                marketService = marketService,
                marketUtils = PreviousClosePriceDate(DateUtils()),
                fxRateRepository = fxRateRepository,
                conflictTolerantWriter = mock(ConflictTolerantWriter::class.java)
            )
    }

    @Test
    fun `should fall back to cached rates when providers fail`() {
        // No cached rates for Monday
        `when`(fxRateRepository.findByDateRange(mondayDate)).thenReturn(emptyList())
        // Both providers return nothing
        `when`(fxProviderService.getRates(mondayString, null)).thenReturn(emptyList())
        `when`(fxProviderService.getDefaultProviderId()).thenReturn("FRANKFURTER")
        // Friday's rates exist in cache
        `when`(fxRateRepository.findMostRecentBefore(mondayDate)).thenReturn(fridayRates)
        // Base rate lookup
        `when`(fxRateRepository.findBaseRate(USD)).thenReturn(
            FxRate(
                from = USD,
                to = USD,
                rate = BigDecimal.ONE,
                date = LocalDate.of(1900, 1, 1)
            )
        )

        val request =
            FxRequest(
                rateDate = mondayString,
                pairs = mutableSetOf(IsoCurrencyPair("NZD", "USD"))
            )

        val response = fxRateService.getRates(request, "test-token")

        assertThat(response.data.rates).isNotEmpty
        val nzdUsd = response.data.rates[IsoCurrencyPair("NZD", "USD")]
        assertThat(nzdUsd).isNotNull
        assertThat(nzdUsd!!.rate).isGreaterThan(BigDecimal.ZERO)
    }

    @ParameterizedTest
    @CsvSource("10, true", "11, false")
    fun `should have no rate from more than ten days before the day asked for`(
        daysOld: Long,
        isKnown: Boolean
    ) {
        val stored = fridayRates.map { it.copy(date = mondayDate.minusDays(daysOld)) }
        `when`(fxProviderService.getDefaultProviderId()).thenReturn("FRANKFURTER")
        `when`(fxRateRepository.findMostRecentBefore(mondayDate)).thenReturn(stored)
        `when`(fxRateRepository.findBaseRate(USD)).thenReturn(baseRate)
        val fromCache = answer()
        // A provider can answer with an old rate as well.
        `when`(fxRateRepository.findMostRecentBefore(mondayDate)).thenReturn(emptyList())
        `when`(fxProviderService.getRates(mondayString, null)).thenReturn(stored)

        assertThat(listOf(fromCache, answer()).map { it.containsKey(nzdUsd) }).containsOnly(isKnown)
    }

    @Test
    fun `should leave a pair out, and answer the others, when it has no rate`() {
        `when`(currencyService.getCode("AUD")).thenReturn(AUD)
        `when`(fxProviderService.getDefaultProviderId()).thenReturn("FRANKFURTER")
        `when`(fxRateRepository.findBaseRate(USD)).thenReturn(baseRate)
        `when`(fxProviderService.getRates(mondayString, null))
            .thenReturn(listOf(fridayRates[0].copy(date = LocalDate.of(2020, 1, 2)), fridayRates[1]))

        assertThat(answer(nzdUsd, IsoCurrencyPair("AUD", "USD"))).containsOnlyKeys(nzdUsd)
    }

    private val nzdUsd = IsoCurrencyPair("NZD", "USD")
    private val baseRate = FxRate(from = USD, to = USD, rate = BigDecimal.ONE, date = LocalDate.of(1900, 1, 1))

    private fun answer(vararg pairs: IsoCurrencyPair = arrayOf(nzdUsd)) =
        fxRateService.getRates(FxRequest(mondayString, mutableSetOf(*pairs)), "test-token").data.rates

    @Test
    fun `should have no rate when no cached rates exist and providers fail`() {
        `when`(fxRateRepository.findByDateRange(mondayDate)).thenReturn(emptyList())
        `when`(fxProviderService.getRates(mondayString, null)).thenReturn(emptyList())
        `when`(fxProviderService.getDefaultProviderId()).thenReturn("FRANKFURTER")
        // No cached rates at all
        `when`(fxRateRepository.findMostRecentBefore(mondayDate)).thenReturn(emptyList())

        `when`(fxRateRepository.findBaseRate(USD)).thenReturn(baseRate)

        assertThat(answer()).isEmpty()
    }

    @Test
    fun `should not fall back when providers succeed`() {
        val mondayRates =
            listOf(
                FxRate(
                    from = USD,
                    to = NZD,
                    rate = BigDecimal("1.64"),
                    date = mondayDate,
                    provider = "FRANKFURTER"
                )
            )

        // No cached rates for Monday triggers provider fetch
        `when`(fxRateRepository.findByDateRange(mondayDate)).thenReturn(emptyList())
        `when`(fxProviderService.getRates(mondayString, null)).thenReturn(mondayRates)
        `when`(fxProviderService.getDefaultProviderId()).thenReturn("FRANKFURTER")
        // Base rate
        `when`(fxRateRepository.findBaseRate(USD)).thenReturn(
            FxRate(
                from = USD,
                to = USD,
                rate = BigDecimal.ONE,
                date = LocalDate.of(1900, 1, 1)
            )
        )

        val request =
            FxRequest(
                rateDate = mondayString,
                pairs = mutableSetOf(IsoCurrencyPair("NZD", "USD"))
            )

        val response = fxRateService.getRates(request, "test-token")

        assertThat(response.data.rates).isNotEmpty
        val nzdUsd = response.data.rates[IsoCurrencyPair("NZD", "USD")]
        assertThat(nzdUsd).isNotNull
    }

    @Test
    fun `should date a pair rate by the cached rates it fell back to`() {
        `when`(currencyService.getCode("AUD")).thenReturn(AUD)
        `when`(fxRateRepository.findByDateRange(mondayDate)).thenReturn(emptyList())
        `when`(fxProviderService.getRates(mondayString, null)).thenReturn(emptyList())
        `when`(fxProviderService.getDefaultProviderId()).thenReturn("FRANKFURTER")
        `when`(fxRateRepository.findMostRecentBefore(mondayDate)).thenReturn(fridayRates)
        `when`(fxRateRepository.findBaseRate(USD)).thenReturn(
            FxRate(from = USD, to = USD, rate = BigDecimal.ONE, date = LocalDate.of(1900, 1, 1))
        )

        val nzdAud = fxRateService.getPairRate("NZD", "AUD", mondayString)

        // AUD per NZD = USD->AUD / USD->NZD
        assertThat(nzdAud.rate).isEqualByComparingTo("0.94444444")
        assertThat(nzdAud.date).isEqualTo(fridayDate)
        assertThat(nzdAud.from.code).isEqualTo("NZD")
        assertThat(nzdAud.to.code).isEqualTo("AUD")
    }
}