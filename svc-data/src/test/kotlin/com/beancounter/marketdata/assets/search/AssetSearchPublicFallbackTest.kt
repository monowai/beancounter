package com.beancounter.marketdata.assets.search

import com.beancounter.common.contracts.AssetSearchResult
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Market
import com.beancounter.common.utils.BcJson
import com.beancounter.marketdata.assets.figi.FigiAsset
import com.beancounter.marketdata.assets.figi.FigiConfig
import com.beancounter.marketdata.assets.figi.FigiFilterResponse
import com.beancounter.marketdata.assets.figi.FigiFilterResult
import com.beancounter.marketdata.assets.figi.FigiGateway
import com.beancounter.marketdata.assets.figi.FigiResponse
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.providers.AssetSearchProvider
import com.beancounter.marketdata.providers.MdFactory
import com.beancounter.marketdata.providers.alpha.AlphaConfig
import com.beancounter.marketdata.providers.alpha.AlphaProxy
import com.beancounter.marketdata.providers.marketstack.MarketStackGateway
import com.beancounter.marketdata.registration.SystemUserService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/**
 * Verifies the FIGI -> AlphaVantage fallback for partial public-market
 * ticker searches. FIGI's /v3/search returns mostly options/derivatives
 * for short ticker prefixes (e.g. "COW"), all of which we filter out,
 * leaving the user with "No results found" while typing. Falling back
 * to AlphaVantage SYMBOL_SEARCH gives them fuzzy matches as they type.
 */
class AssetSearchPublicFallbackTest {
    private val usMarket = Market(code = "US", currency = Currency("USD"))

    private val alphaJson =
        """
        {"data":[
          {"symbol":"COWZ","name":"PACER US CASH COWS 100 ETF","type":"ETF",
           "region":"United States","currency":"USD","market":"US"}
        ]}
        """.trimIndent()

    private fun buildService(
        figiTickerHits: Collection<FigiResponse> = emptyList(),
        figiFilterHits: FigiFilterResponse = FigiFilterResponse(),
        alphaResponse: String = alphaJson,
        alphaProxy: AlphaProxy = mock { on { search(any(), any()) } doReturn alphaResponse },
        marketProvider: AssetSearchProvider =
            mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
        allProviders: Collection<AssetSearchProvider> = listOf(marketProvider),
        dbAssets: List<com.beancounter.common.model.Asset> = emptyList(),
        // onSupportedMarket / toLocalSearchResult resolve via getMarketOrNull, not getMarket —
        // see its KDoc on MarketService (#1088). getMarket is still stubbed for the unrelated
        // searchViaConfiguredProvider, FigiAssetSearch.inMarket and MarketStack search paths.
        marketService: MarketService =
            mock {
                on { getMarket(any()) } doReturn usMarket
                // Two explicit matchers, not getMarketOrNull(any()): the Kotlin default
                // parameter (orByAlias) is filled in via the synthetic `$default` bridge,
                // which passes a raw `true` rather than a matcher for the second argument.
                // Mixing one matcher with that raw value trips Mockito's "N matchers
                // expected, 1 recorded" — see getMarketOrNull's KDoc on MarketService (#1088).
                on { getMarketOrNull(any(), any()) } doReturn usMarket
            }
    ): Pair<AssetSearchService, AlphaProxy> {
        val alphaConfig =
            mock<AlphaConfig> {
                on { isNullMarket(any()) } doReturn true
                on { translateSymbol(any()) } doReturn "COW"
                on { getObjectMapper() } doReturn BcJson.objectMapper
            }
        val figiGateway =
            mock<FigiGateway> {
                on { search(any(), any()) } doReturn figiTickerHits
                on { filter(any(), any()) } doReturn figiFilterHits
            }
        val figiConfig =
            FigiConfig().apply {
                apiKey = "test"
                enabled = true
                searchMarkets = "US"
            }
        val mdFactory =
            mock<MdFactory> {
                on { getSearchProvider(any()) } doReturn marketProvider
                on { getSearchProviders() } doReturn allProviders.toList()
            }
        val figiAssetSearch = FigiAssetSearch(figiGateway, figiConfig, marketService)
        val service =
            AssetSearchService(
                assetRepository =
                    mock { on { searchByCodeOrName(any()) } doReturn dbAssets },
                figiAssetSearch = figiAssetSearch,
                providerSearchChain =
                    ProviderSearchChain(
                        alphaProxy = alphaProxy,
                        alphaConfig = alphaConfig,
                        marketStackGateway = mock<MarketStackGateway>(),
                        marketStackConfig =
                            mock {
                                on { markets } doReturn ""
                                on { apiKey } doReturn "test"
                            },
                        figiAssetSearch = figiAssetSearch,
                        marketService = marketService
                    ),
                marketService = marketService,
                systemUserService = mock<SystemUserService>(),
                assetAccessControl = mock { on { isPublicOrOwn(any()) } doReturn true },
                mdFactory = mdFactory
            )
        return service to alphaProxy
    }

    @Test
    fun `falls back to AlphaVantage when FIGI returns no allowed results`() {
        val (service, alphaProxy) = buildService()

        val results = service.search("COW", "US")

        assertThat(results.data)
            .extracting<String> { it.symbol }
            .containsExactly("COWZ")
        verify(alphaProxy).search(any(), any())
    }

    @Test
    fun `excludes results that sit on no supported BC market`() {
        // A provider surfaced a result on a venue BC doesn't model (XETRA). The UI would post that
        // market to /api/assets and 404 — the central guard must drop it before it ever surfaces.
        val unsupported = "XETRA"
        val onXetra =
            AssetSearchResult(
                symbol = "XYZ",
                name = "Some Frankfurt Listing",
                type = "ETF",
                region = unsupported,
                currency = "EUR",
                market = unsupported
            )
        val provider =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doReturn listOf(onXetra)
            }
        val strictMarkets =
            mock<MarketService> {
                on { getMarket("US") } doReturn usMarket
                // onSupportedMarket's actual call — see its KDoc on MarketService (#1088).
                // An unmappable venue now returns null rather than throwing.
                on { getMarketOrNull("US") } doReturn usMarket
                on { getMarketOrNull(unsupported) } doReturn null
            }
        val (service, _) = buildService(marketProvider = provider, marketService = strictMarkets)

        val results = service.search("XYZ", "US")

        assertThat(results.data).isEmpty()
    }

    @Test
    fun `global FIGI search drops results whose exchCode does not map to a BC market`() {
        val figiFilterHits =
            FigiFilterResponse(
                data =
                    listOf(
                        // VG / UF / UT / UC are not in FigiConfig.EXCHANGE_CODES.
                        // Returning them raw made the lookup UI post unknown
                        // market codes to /api/assets and trigger a 404.
                        FigiFilterResult(
                            ticker = "GCOW",
                            name = "PACER GLOBAL CASH COWS DIVID",
                            exchCode = "VG",
                            securityType2 = MUTUAL_FUND
                        ),
                        FigiFilterResult(
                            ticker = "GCOW",
                            name = "PACER GLOBAL CASH COWS DIVID",
                            exchCode = "UF",
                            securityType2 = MUTUAL_FUND
                        ),
                        FigiFilterResult(
                            ticker = "COWZ",
                            name = "PACER US CASH COWS 100 ETF",
                            exchCode = "US",
                            securityType2 = MUTUAL_FUND
                        )
                    )
            )
        val (service, _) =
            buildService(
                figiFilterHits = figiFilterHits,
                alphaProxy = mock<AlphaProxy>()
            )

        val results = service.search("COW", "FIGI")

        assertThat(results.data)
            .extracting<String> { it.market }
            .containsExactly("US")
        assertThat(results.data.first().symbol).isEqualTo("COWZ")
    }

    @Test
    fun `does not call AlphaVantage when FIGI ticker mapping returns matches`() {
        val tickerHit =
            FigiResponse(
                data =
                    listOf(
                        FigiAsset(
                            ticker = "COWZ",
                            name = "PACER US CASH COWS 100 ETF",
                            securityType2 = "Mutual Fund"
                        )
                    ),
                error = null
            )
        val alphaProxy = mock<AlphaProxy>()
        val (service, _) = buildService(figiTickerHits = listOf(tickerHit), alphaProxy = alphaProxy)

        val results = service.search("COWZ", "US")

        assertThat(results.data).isNotEmpty
        assertThat(results.data.first().symbol).isEqualTo("COWZ")
        verify(alphaProxy, never()).search(any(), any())
    }

    @Test
    fun `market search routes through configured price provider before legacy chain`() {
        val provider =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doReturn
                    listOf(
                        AssetSearchResult(
                            symbol = "HYSA",
                            name = HYSA_NAME,
                            type = "ETF",
                            region = "US",
                            currency = "USD",
                            market = "US"
                        )
                    )
            }
        val alphaProxy = mock<AlphaProxy>()
        val (service, _) = buildService(marketProvider = provider, alphaProxy = alphaProxy)

        val results = service.search("HYSA", "US")

        assertThat(results.data)
            .extracting<String> { it.symbol }
            .containsExactly("HYSA")
        verify(provider).searchAssets(eq("HYSA"), eq("US"))
        verify(alphaProxy, never()).search(any(), any())
    }

    @Test
    fun `null-market search fans out across all registered providers`() {
        val provider =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doReturn
                    listOf(
                        AssetSearchResult(
                            symbol = "HYSA",
                            name = HYSA_NAME,
                            type = "ETF",
                            region = "US",
                            currency = "USD",
                            market = "US"
                        )
                    )
            }
        val alphaProxy = mock<AlphaProxy>()
        val (service, _) =
            buildService(
                marketProvider =
                    mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                allProviders = listOf(provider),
                alphaProxy = alphaProxy
            )

        val results = service.search("HYSA", null)

        assertThat(results.data)
            .extracting<String> { it.symbol }
            .contains("HYSA")
        // Forwarded market must be null — anyOrNull() would mask a leaked non-null.
        verify(provider).searchAssets(eq("HYSA"), isNull())
        // Header-bar search must not hit AlphaVantage as a side effect of the fan-out.
        verify(alphaProxy, never()).search(any(), any())
    }

    @Test
    fun `DB substring-only match does not shadow provider exact-code match`() {
        // Regression: searching "TSM" only returned "Huntsman" (DB substring on name) and never
        // surfaced Taiwan Semiconductor from the provider fan-out. Fix: short-circuit on
        // exact-code DB match only; otherwise merge DB + fan-out.
        val huntsman =
            com.beancounter.common.model.Asset(
                id = "huntsman-us",
                code = "HUN",
                name = "Huntsman Corporation",
                market =
                    com.beancounter.common.model
                        .Market("NYSE", currencyId = "USD"),
                marketCode = "NYSE",
                category = "Equity"
            )
        val provider =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doReturn
                    listOf(
                        AssetSearchResult(
                            symbol = "TSM",
                            name = "Taiwan Semiconductor Manufacturing",
                            type = "ADR",
                            region = "US",
                            currency = "USD",
                            market = "US"
                        )
                    )
            }
        val (service, _) =
            buildService(
                marketProvider =
                    mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                allProviders = listOf(provider),
                dbAssets = listOf(huntsman)
            )

        val results = service.search("TSM", null)

        assertThat(results.data)
            .extracting<String> { it.symbol }
            .contains("TSM", "HUN")
        verify(provider).searchAssets(eq("TSM"), isNull())
    }

    @Test
    fun `exact-code DB match short-circuits the provider fan-out`() {
        // Inverse of the TSM/Huntsman regression: when the DB already has an exact code match,
        // don't burn external provider calls on every keystroke.
        val tsm =
            com.beancounter.common.model.Asset(
                id = "tsm-us",
                code = "TSM",
                name = "Taiwan Semiconductor ADR",
                market =
                    com.beancounter.common.model
                        .Market("NYSE", currencyId = "USD"),
                marketCode = "NYSE",
                category = "Equity"
            )
        val provider = mock<AssetSearchProvider>()
        val (service, _) =
            buildService(
                marketProvider =
                    mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                allProviders = listOf(provider),
                dbAssets = listOf(tsm)
            )

        val results = service.search("TSM", null)

        assertThat(results.data)
            .extracting<String> { it.symbol }
            .containsExactly("TSM")
        verify(provider, never()).searchAssets(any(), anyOrNull())
    }

    @Test
    fun `null-market fan-out returns US-market hits before non-US`() {
        val provider =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doReturn
                    listOf(
                        AssetSearchResult(
                            symbol = "ABC",
                            name = "ABC London",
                            type = "Equity",
                            region = "LON",
                            currency = "GBP",
                            market = "LON"
                        ),
                        AssetSearchResult(
                            symbol = "ABC",
                            name = "ABC US",
                            type = "Equity",
                            region = "US",
                            currency = "USD",
                            market = "US"
                        )
                    )
            }
        val (service, _) =
            buildService(
                marketProvider =
                    mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                allProviders = listOf(provider)
            )

        val results = service.search("ABC", null)

        assertThat(results.data)
            .extracting<String> { it.market }
            .containsExactly("US", "LON")
    }

    @Test
    fun `null-market fan-out keeps healthy provider results when sibling throws`() {
        // Regression guard for the supervisorScope wrapper: a thrown provider must not
        // cancel siblings or propagate up. Real-world trigger: EODHD connect-timeout while
        // FIGI/Alpha are healthy.
        val healthy =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doReturn
                    listOf(
                        AssetSearchResult(
                            symbol = "HYSA",
                            name = HYSA_NAME,
                            type = "ETF",
                            region = "US",
                            currency = "USD",
                            market = "US"
                        )
                    )
            }
        val broken =
            mock<AssetSearchProvider> {
                on { searchAssets(any(), anyOrNull()) } doThrow RuntimeException("upstream down")
                on { getId() } doReturn "BROKEN"
            }
        val (service, _) =
            buildService(
                marketProvider =
                    mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                allProviders = listOf(broken, healthy)
            )

        val results = service.search("HYSA", null)

        assertThat(results.data)
            .extracting<String> { it.symbol }
            .contains("HYSA")
    }

    @Test
    fun `market-scoped search returns the row for the requested market even when another market shares the code`() {
        // Regression: searchLocalDbAssets deduped by code+US-priority across ALL markets before
        // searchMarketAssets applied its market filter, so a US row for the same code silently
        // discarded the LON row — a market-scoped lookup for LON then found nothing.
        val smotUs =
            com.beancounter.common.model.Asset(
                id = "smot-us",
                code = "SMOT",
                name = "VanEck SMOT US",
                market =
                    com.beancounter.common.model
                        .Market("US", currencyId = "USD"),
                marketCode = "US",
                category = "Equity"
            )
        val smotLon =
            com.beancounter.common.model.Asset(
                id = "smot-lon",
                code = "SMOT",
                name = "VanEck SMOT LON",
                market =
                    com.beancounter.common.model
                        .Market("LON", currencyId = "USD"),
                marketCode = "LON",
                category = "Equity"
            )
        val (service, _) =
            buildService(
                marketProvider = mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                dbAssets = listOf(smotUs, smotLon),
                alphaProxy = mock<AlphaProxy>()
            )

        val results = service.search("SMOT", "LON")

        assertThat(results.data)
            .extracting<String> { it.market }
            .containsExactly("LON")
    }

    @Test
    fun `null-market search returns every market variant of a colliding code`() {
        // Regression: searchLocalDbAssets deduped null-market DB hits down to one row per
        // code (US-priority tiebreak), so a newly created LON asset sharing a US ticker
        // (e.g. SMOT) never reached the header search results at all.
        val smotUs =
            com.beancounter.common.model.Asset(
                id = "smot-us",
                code = "SMOT",
                name = "VanEck SMOT US",
                market =
                    com.beancounter.common.model
                        .Market("US", currencyId = "USD"),
                marketCode = "US",
                category = "Equity"
            )
        val smotLon =
            com.beancounter.common.model.Asset(
                id = "smot-lon",
                code = "SMOT",
                name = "VanEck SMOT LON",
                market =
                    com.beancounter.common.model
                        .Market("LON", currencyId = "USD"),
                marketCode = "LON",
                category = "Equity"
            )
        val (service, _) =
            buildService(
                marketProvider = mock { on { searchAssets(any(), anyOrNull()) } doReturn emptyList() },
                dbAssets = listOf(smotUs, smotLon),
                alphaProxy = mock<AlphaProxy>()
            )

        val results = service.search("SMOT", null)

        assertThat(results.data)
            .extracting<String> { it.market }
            .containsExactlyInAnyOrder("US", "LON")
    }

    companion object {
        private const val MUTUAL_FUND = "Mutual Fund"
        private const val HYSA_NAME = "Pacer International HY Corp Bond ETF"
    }
}