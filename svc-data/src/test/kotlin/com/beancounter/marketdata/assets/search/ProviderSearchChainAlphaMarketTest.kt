package com.beancounter.marketdata.assets.search

import com.beancounter.marketdata.assets.figi.FigiConfig
import com.beancounter.marketdata.providers.alpha.AlphaConfig
import com.beancounter.marketdata.providers.alpha.AlphaProxy
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.groups.Tuple.tuple
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/**
 * AlphaVantage SYMBOL_SEARCH answers globally. A market-scoped search must not label a
 * listing from another exchange with the market the user asked for, or the trade is booked
 * against a market the asset does not trade on.
 */
class ProviderSearchChainAlphaMarketTest {
    private val alphaSearch =
        """
        {"bestMatches": [
          {"1. symbol": "ABCX", "2. name": "Abc Fund", "3. type": "Mutual Fund",
           "4. region": "United States", "8. currency": "USD"},
          {"1. symbol": "ABC.LON", "2. name": "Abc UCITS ETF", "3. type": "ETF",
           "4. region": "United Kingdom", "8. currency": "USD"}
        ]}
        """.trimIndent()

    private val chain =
        ProviderSearchChain(
            alphaProxy = mock<AlphaProxy> { on { search(any(), any()) } doReturn alphaSearch },
            alphaConfig = AlphaConfig(),
            marketStackGateway = mock(),
            marketStackConfig =
                mock {
                    on { markets } doReturn ""
                    on { apiKey } doReturn "test"
                },
            figiAssetSearch =
                FigiAssetSearch(
                    mock(),
                    FigiConfig().apply { searchMarkets = "" },
                    mock()
                ),
            marketService = mock()
        )

    @Test
    fun `should not label a foreign listing with the requested US market`() {
        val results = chain.search("ABC", "US").data

        assertThat(results)
            .extracting("symbol", "market")
            .containsExactly(
                tuple("ABCX", "US")
            )
    }

    @Test
    fun `should carry each hit's region but no market when the search is unscoped`() {
        val results = chain.search("ABC", null).data

        assertThat(results)
            .extracting("symbol", "region", "market")
            .containsExactly(
                tuple("ABCX", "United States", null),
                tuple("ABC.LON", "United Kingdom", null)
            )
    }
}