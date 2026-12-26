package com.beancounter.marketdata.price

import com.beancounter.common.model.Asset
import com.beancounter.common.model.Status
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.providers.MdFactory
import com.beancounter.marketdata.providers.ProviderUtils
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import java.time.LocalDate

/**
 * A refresh for an asset that resolves to no price provider must be a no-op,
 * not throw NoSuchElementException.
 */
class MarketDataUtilityServiceTest {
    @Test
    fun `refresh does nothing for an inactive public asset with no provider`() {
        val asset = Asset(code = "GONE", market = NASDAQ, status = Status.Inactive)
        val providerUtils = ProviderUtils(Mockito.mock(MdFactory::class.java))
        val priceService = mock<PriceService>()
        val service = MarketDataUtilityService(providerUtils, priceService)

        assertThatCode {
            service.refresh(asset, "2024-01-02")
        }.doesNotThrowAnyException()

        verify(priceService, never()).getMarketDataCount(any<String>(), any<LocalDate>())
        verify(priceService, never()).handle(any())
    }
}