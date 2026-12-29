package com.beancounter.marketdata.price

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.common.contracts.MarketResponse
import com.beancounter.common.contracts.OffMarketPriceRequest
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.PriceHistoryResponse
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.contracts.PriceResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.MarketData
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.CASH_MARKET
import com.beancounter.marketdata.Constants.Companion.US
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetFinder
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.price.backfill.PriceBackfillCoordinator
import com.beancounter.marketdata.providers.MdFactory
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.`when`
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import tools.jackson.module.kotlin.readValue
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Optional

/**
 * MVC tests related to market activities.
 */
@SpringMvcDbTest
internal class PriceControllerTests
    @Autowired
    private constructor(
        private val mockMvc: MockMvc,
        private val mockAuthConfig: MockAuthConfig,
        private val mdFactory: MdFactory
    ) {
        @MockitoBean
        private lateinit var jwtDecoder: JwtDecoder

        @MockitoBean
        private lateinit var marketDataRepo: MarketDataRepo

        private lateinit var priceDate: LocalDate
        private val mockPrice = BigDecimal("999.99")
        private val asset: Asset =
            Asset(
                code = "dummy",
                market = US
            )

        @MockitoBean
        private lateinit var assetService: AssetService

        @MockitoBean
        private lateinit var assetFinder: AssetFinder

        @MockitoSpyBean
        private lateinit var marketDataService: MarketDataService

        @MockitoBean
        private lateinit var priceBackfillCoordinator: PriceBackfillCoordinator

        @MockitoBean
        private lateinit var liveQuoteService: LiveQuoteService

        @BeforeEach
        fun setUp() {
            `when`(
                assetService.find(asset.id)
            ).thenReturn(asset)
            `when`(
                assetFinder.findLocally(
                    AssetInput(
                        asset.market.code,
                        asset.code
                    )
                )
            ).thenReturn(asset)

            val marketDataProvider = mdFactory.getMarketDataProvider(asset.market)
            priceDate =
                marketDataProvider.getDate(
                    asset.market,
                    PriceRequest.of(
                        AssetInput(
                            market = asset.market.code,
                            code = asset.code
                        )
                    )
                )
            `when`(
                marketDataRepo.findByAssetIdAndPriceDate(
                    asset.id,
                    priceDate
                )
            ).thenReturn(
                Optional.of(
                    MarketData(
                        asset,
                        close = mockPrice,
                        open = mockPrice,
                        priceDate = priceDate
                    )
                )
            )
            `when`(
                marketDataRepo.findByAssetInAndPriceDate(
                    listOf(asset),
                    priceDate
                )
            ).thenReturn(
                listOf(
                    MarketData(
                        asset,
                        close = mockPrice,
                        open = mockPrice,
                        priceDate = priceDate
                    )
                )
            )
            // Default the coordinator to "accepted" so the ensure-history
            // endpoint reports the requested count. Tests that exercise the
            // reject path override this with a per-test stub.
            `when`(
                priceBackfillCoordinator.scheduleBackfill(any(), any())
            ).thenReturn(true)
        }

        @Test
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun `quote falls back to the stored close when the provider has no live quote`() {
            `when`(assetFinder.find(asset.id)).thenReturn(asset)

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get("/prices/{assetId}/quote", asset.id)
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(MockMvcResultMatchers.status().isOk)
                    .andReturn()
                    .response.contentAsString
            val (data) = objectMapper.readValue(json, PriceResponse::class.java)

            assertThat(data).hasSize(1)
            assertThat(data.first().close).isEqualByComparingTo(mockPrice)
        }

        private fun livePrices(): Collection<MarketData> {
            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .post("/prices/live")
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                            .content(objectMapper.writeValueAsString(PriceRequest(assets = listOf(PriceAsset(asset)))))
                    ).andExpect(MockMvcResultMatchers.status().isOk)
                    .andReturn()
                    .response.contentAsString
            return objectMapper.readValue(json, PriceResponse::class.java).data
        }

        @Test
        fun `live prices show the live quote over the stored close`() {
            val stored = MarketData(asset, close = mockPrice, priceDate = priceDate)
            doReturn(PriceResponse(listOf(stored))).`when`(marketDataService).getAssetPrices(any())
            val quote = MarketData(asset, close = BigDecimal("1010.00"), priceDate = priceDate.plusDays(1))
            `when`(liveQuoteService.livePrices(any(), any())).thenReturn(mapOf(asset.id to quote))

            val data = livePrices()

            assertThat(data).hasSize(1)
            assertThat(data.first().close).isEqualByComparingTo("1010.00")
            assertThat(data.first().priceDate).isEqualTo(priceDate.plusDays(1))
        }

        @Test
        fun `live prices fall back to the stored close when there is no live quote`() {
            val stored = MarketData(asset, close = mockPrice, priceDate = priceDate)
            doReturn(PriceResponse(listOf(stored))).`when`(marketDataService).getAssetPrices(any())

            val data = livePrices()

            assertThat(data).hasSize(1)
            assertThat(data.first().close).isEqualByComparingTo(mockPrice)
        }

        @Test
        fun is_ContextLoaded() {
            assertThat(mockMvc).isNotNull
        }

        @Test
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_MarketsReturned() {
            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get("/markets")
                            .with(
                                SecurityMockMvcRequestPostProcessors
                                    .jwt()
                                    .jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val (data) =
                objectMapper.readValue(
                    json,
                    MarketResponse::class.java
                )
            assertThat(data).isNotNull.isNotEmpty
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_PriceFromMarketAssetFound() {
            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get(
                                "/prices/{marketId}/{assetId}",
                                asset.market.code,
                                asset.code
                            ).with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val (data) = objectMapper.readValue<PriceResponse>(json)
            assertThat(data).isNotNull.hasSize(1)
            val marketData = data.iterator().next()
            assertThat(marketData)
                .hasFieldOrPropertyWithValue(
                    "asset.id",
                    asset.id
                ).hasFieldOrPropertyWithValue(
                    "open",
                    mockPrice
                ).hasFieldOrPropertyWithValue(
                    "priceDate",
                    priceDate
                )
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_HistoricalPriceReturnedForAsAt() {
            val historicalDate = "2024-01-15"
            val marketDataProvider = mdFactory.getMarketDataProvider(asset.market)
            val historicalPriceDate =
                marketDataProvider.getDate(
                    asset.market,
                    PriceRequest(
                        date = historicalDate,
                        assets = listOf(PriceAsset(asset)),
                        currentMode = false
                    )
                )
            val historicalPrice = BigDecimal("888.88")
            `when`(
                marketDataRepo.findByAssetIdAndPriceDate(
                    asset.id,
                    historicalPriceDate
                )
            ).thenReturn(
                Optional.of(
                    MarketData(
                        asset,
                        close = historicalPrice,
                        open = historicalPrice,
                        priceDate = historicalPriceDate
                    )
                )
            )
            `when`(
                marketDataRepo.findByAssetInAndPriceDate(
                    listOf(asset),
                    historicalPriceDate
                )
            ).thenReturn(
                listOf(
                    MarketData(
                        asset,
                        close = historicalPrice,
                        open = historicalPrice,
                        priceDate = historicalPriceDate
                    )
                )
            )

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get(
                                "/prices/{marketId}/{assetId}",
                                asset.market.code,
                                asset.code
                            ).param("asAt", historicalDate)
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val (data) = objectMapper.readValue<PriceResponse>(json)
            assertThat(data).isNotNull.hasSize(1)
            val marketData = data.iterator().next()
            assertThat(marketData)
                .hasFieldOrPropertyWithValue(
                    "close",
                    historicalPrice
                ).hasFieldOrPropertyWithValue(
                    "priceDate",
                    historicalPriceDate
                )
        }

        private val assetCode = "assetCode"

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_MdCollectionReturnedForCashAssets() {
            val cashAsset =
                getTestAsset(
                    CASH_MARKET,
                    assetCode
                )
            val assetInput =
                listOf(
                    PriceAsset(
                        market = CASH_MARKET.code,
                        code = assetCode
                    )
                )

            val priceRequest =
                PriceRequest(
                    assets = assetInput
                )

            val resolved =
                PriceRequest(
                    assets =
                        listOf(
                            PriceAsset(
                                market = CASH_MARKET.code,
                                code = assetCode,
                                resolvedAsset = cashAsset
                            )
                        )
                )

            // Add in the resolved asset
            `when`(assetService.resolveAssets(priceRequest))
                .thenReturn(resolved)

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .post("/prices")
                            .contentType(MediaType.APPLICATION_JSON_VALUE)
                            .with(
                                SecurityMockMvcRequestPostProcessors
                                    .jwt()
                                    .jwt(mockAuthConfig.getUserToken())
                            ).content(
                                objectMapper.writeValueAsString(
                                    priceRequest
                                )
                            )
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val (data) =
                objectMapper.readValue(
                    json,
                    PriceResponse::class.java
                )
            assertThat(data).isNotNull.hasSize(assetInput.size)
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_PrivateMarketPriceWritten() {
            val privateMarketAsset =
                getTestAsset(
                    market = Market(PrivateMarketDataProvider.ID),
                    code = assetCode
                )
            val privateMarketPrice =
                OffMarketPriceRequest(
                    privateMarketAsset.id,
                    closePrice = BigDecimal("999.0")
                )

            `when`(assetService.find(assetCode)).thenReturn(privateMarketAsset)
            `when`(assetFinder.find(privateMarketAsset.id)).thenReturn(privateMarketAsset)
            `when`(
                marketDataRepo.findByAssetIdAndPriceDate(
                    privateMarketAsset.id,
                    DateUtils().getFormattedDate(privateMarketPrice.date)
                )
            ).thenReturn(Optional.empty())

            `when`(
                marketDataRepo.save(
                    MarketData(
                        asset = privateMarketAsset,
                        priceDate = DateUtils().getFormattedDate(privateMarketPrice.date),
                        close = privateMarketPrice.closePrice,
                        source = "USER"
                    )
                )
            ).thenReturn(
                MarketData(
                    asset = privateMarketAsset,
                    close = privateMarketPrice.closePrice,
                    source = "USER"
                )
            )
            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .post("/prices/write")
                            .contentType(MediaType.APPLICATION_JSON_VALUE)
                            .with(
                                SecurityMockMvcRequestPostProcessors
                                    .jwt()
                                    .jwt(mockAuthConfig.getUserToken())
                            ).content(
                                objectMapper.writeValueAsString(
                                    privateMarketPrice
                                )
                            )
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val (data) =
                objectMapper.readValue(
                    json,
                    PriceResponse::class.java
                )
            assertThat(data).isNotNull.hasSize(1)
            assertThat(data.iterator().next()).hasFieldOrPropertyWithValue(
                "close",
                privateMarketPrice.closePrice
            )
        }

        @Test
        fun `should return 400 when an off-market write records no price`() {
            val privateMarketAsset =
                getTestAsset(
                    market = Market(PrivateMarketDataProvider.ID),
                    code = assetCode
                )
            val request =
                OffMarketPriceRequest(
                    privateMarketAsset.id,
                    closePrice = BigDecimal("0.00")
                )
            `when`(assetFinder.find(privateMarketAsset.id)).thenReturn(privateMarketAsset)
            `when`(
                marketDataRepo.findByAssetIdAndPriceDate(
                    privateMarketAsset.id,
                    DateUtils().getFormattedDate(request.date)
                )
            ).thenReturn(Optional.empty())

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post("/prices/write")
                        .contentType(MediaType.APPLICATION_JSON_VALUE)
                        .with(
                            SecurityMockMvcRequestPostProcessors
                                .jwt()
                                .jwt(mockAuthConfig.getUserToken())
                        ).content(objectMapper.writeValueAsString(request))
                ).andExpect(MockMvcResultMatchers.status().isBadRequest)
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_PriceHistoryReturnedForDateRange() {
            val from = LocalDate.of(2024, 1, 1)
            val to = LocalDate.of(2024, 1, 3)
            val history =
                listOf(
                    MarketData(asset, close = BigDecimal("10.00"), priceDate = from),
                    MarketData(asset, close = BigDecimal("11.00"), priceDate = from.plusDays(1)),
                    MarketData(asset, close = BigDecimal("12.00"), priceDate = to)
                )
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(
                marketDataRepo.findPriceHistory(
                    asset.id,
                    from,
                    to
                )
            ).thenReturn(history)

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get("/prices/{assetId}/history", asset.id)
                            .param("from", from.toString())
                            .param("to", to.toString())
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val response = objectMapper.readValue<PriceHistoryResponse>(json)
            assertThat(response.asset.id).isEqualTo(asset.id)
            assertThat(response.prices).hasSize(3)
            val list = response.prices.toList()
            assertThat(list[0].priceDate).isEqualTo(from)
            assertThat(list[0].close).isEqualByComparingTo(BigDecimal("10.00"))
            assertThat(list[2].priceDate).isEqualTo(to)
            assertThat(list[2].close).isEqualByComparingTo(BigDecimal("12.00"))
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_PriceHistoryBackfilledOnEmpty() {
            val from = LocalDate.of(2024, 1, 1)
            val to = LocalDate.of(2024, 1, 3)
            val backfilledRow = MarketData(asset, close = BigDecimal("21.00"), priceDate = from)
            org.mockito.Mockito
                .doNothing()
                .`when`(marketDataService)
                .backFill(eq(asset.id), any())
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            // First call (no history yet) returns empty; after backfill the second
            // call returns the freshly-persisted row.
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to))
                .thenReturn(emptyList())
                .thenReturn(listOf(backfilledRow))

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get("/prices/{assetId}/history", asset.id)
                            .param("from", from.toString())
                            .param("to", to.toString())
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(MockMvcResultMatchers.status().isOk)
                    .andReturn()
                    .response.contentAsString
            val response = objectMapper.readValue<PriceHistoryResponse>(json)
            assertThat(response.prices).hasSize(1)
            assertThat(response.prices.first().close).isEqualByComparingTo(BigDecimal("21.00"))
            val fromCaptor = argumentCaptor<LocalDate>()
            org.mockito.Mockito
                .verify(marketDataService)
                .backFill(eq(asset.id), fromCaptor.capture())
            // `from` (2024-01-01) sits within the 10-year cap, so targetFrom is `from` unchanged.
            assertThat(fromCaptor.firstValue).isEqualTo(from)
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_PriceHistoryBackfillFromDateCappedAtTenYears() {
            // Caller asks for 15y of history. Controller must coerce the backfill
            // start date to today-10y so a sloppy/malicious caller can't drive
            // arbitrarily-deep provider calls.
            val today = LocalDate.now()
            val from = today.minusYears(15)
            val to = today
            org.mockito.Mockito
                .doNothing()
                .`when`(marketDataService)
                .backFill(eq(asset.id), any())
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to))
                .thenReturn(emptyList())
                .thenReturn(emptyList())

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("/prices/{assetId}/history", asset.id)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            val cappedCaptor = argumentCaptor<LocalDate>()
            org.mockito.Mockito
                .verify(marketDataService)
                .backFill(eq(asset.id), cappedCaptor.capture())
            assertThat(cappedCaptor.firstValue).isEqualTo(today.minusYears(10))
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_AsyncBackfillScheduledWhenEarliestLaterThanFrom() {
            // The DB only has prices from after a recent purchase, but the user
            // requests a wider window. We return what we have immediately and
            // schedule an async backfill so the next request gets the extended
            // history without paying provider latency now.
            val today = LocalDate.now()
            val from = today.minusMonths(12)
            val to = today
            val purchaseDate = today.minusMonths(8)
            val initial = listOf(MarketData(asset, close = BigDecimal("10.00"), priceDate = purchaseDate))
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to)).thenReturn(initial)

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("/prices/{assetId}/history", asset.id)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            val asyncFromCaptor = argumentCaptor<LocalDate>()
            org.mockito.Mockito
                .verify(priceBackfillCoordinator)
                .scheduleBackfill(eq(asset.id), asyncFromCaptor.capture())
            // `from` (today-12m) is well inside the 10y cap, so targetFrom = from.
            assertThat(asyncFromCaptor.firstValue).isEqualTo(from)
            // Synchronous backfill must NOT happen — we returned what we had.
            org.mockito.Mockito
                .verify(marketDataService, org.mockito.Mockito.never())
                .backFill(eq(asset.id), any())
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_AsyncBackfillScheduledWhenLatestTrailsRequestedTo() {
            // A benchmark nobody holds sits outside the scheduled refresh, so its
            // cached tail rots even though the leading edge is fully covered. The
            // chart's ratio overlay blanks from the stale date onward (it will not
            // carry a close forward past the end of a leg), so the range looks
            // truncated. Schedule the fill; the next open draws to the right edge.
            val today = LocalDate.now()
            val from = today.minusMonths(6)
            val to = today
            val staleTail = today.minusDays(30)
            val cached =
                listOf(
                    MarketData(asset, close = BigDecimal("10.00"), priceDate = from),
                    MarketData(asset, close = BigDecimal("11.00"), priceDate = staleTail)
                )
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to)).thenReturn(cached)

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("/prices/{assetId}/history", asset.id)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            val staleFromCaptor = argumentCaptor<LocalDate>()
            org.mockito.Mockito
                .verify(priceBackfillCoordinator)
                .scheduleBackfill(eq(asset.id), staleFromCaptor.capture())
            assertThat(staleFromCaptor.firstValue).isEqualTo(from)
            // Async only — the caller still gets the cached rows without provider latency.
            org.mockito.Mockito
                .verify(marketDataService, org.mockito.Mockito.never())
                .backFill(eq(asset.id), any())
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_AsyncBackfillScheduledWhenSeriesHasInternalGap() {
            // Both edges are covered but the middle is missing: the row after the
            // hole shows a "daily" change that really spans the hole. Schedule the
            // fill so the hole closes and the change is recomputed.
            val today = LocalDate.now()
            val from = today.minusMonths(6)
            val to = today
            val holeStart = today.minusDays(40)
            val cached =
                listOf(
                    MarketData(asset, close = BigDecimal("10.00"), priceDate = from),
                    MarketData(asset, close = BigDecimal("10.50"), priceDate = holeStart),
                    MarketData(asset, close = BigDecimal("11.00"), priceDate = today.minusDays(1))
                )
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to)).thenReturn(cached)

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("/prices/{assetId}/history", asset.id)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            org.mockito.Mockito
                .verify(priceBackfillCoordinator)
                .scheduleBackfill(eq(asset.id), eq(from))
            org.mockito.Mockito
                .verify(marketDataService, org.mockito.Mockito.never())
                .backFill(eq(asset.id), any())
        }

        private fun dailySeries(
            from: LocalDate,
            to: LocalDate
        ): List<MarketData> =
            generateSequence(from) { it.plusDays(1) }
                .takeWhile { !it.isAfter(to) }
                .map { MarketData(asset, close = BigDecimal("10.00"), priceDate = it) }
                .toList()

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_NoBackfillWhenTailIsOnlyWeekendStale() {
            // Friday's close read on Monday is not a gap. Without a tolerance the
            // chart would schedule a provider call on every open for every asset,
            // burning one quota unit per asset per cooldown window for no rows.
            val today = LocalDate.now()
            val from = today.minusMonths(6)
            val to = today
            val cached =
                dailySeries(from, today.minusDays(3))
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to)).thenReturn(cached)

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("/prices/{assetId}/history", asset.id)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            org.mockito.Mockito
                .verify(priceBackfillCoordinator, org.mockito.Mockito.never())
                .scheduleBackfill(any(), any())
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_EnsureHistoryEndpointSchedulesPerAsset() {
            val body =
                """{"assetIds":["asset-1","asset-2","asset-3"],"fromDate":"2020-01-01"}"""

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post("/prices/ensure-history")
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                        .content(body)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            val assetIdCaptor = argumentCaptor<String>()
            val ensureFromCaptor = argumentCaptor<LocalDate>()
            org.mockito.Mockito
                .verify(priceBackfillCoordinator, org.mockito.Mockito.times(3))
                .scheduleBackfill(assetIdCaptor.capture(), ensureFromCaptor.capture())
            // Body fromDate is 2020-01-01, well inside the 10y cap, so each asset
            // is scheduled against the same forwarded targetFrom.
            val expectedFrom = LocalDate.of(2020, 1, 1)
            assertThat(assetIdCaptor.allValues).containsExactlyInAnyOrder("asset-1", "asset-2", "asset-3")
            assertThat(ensureFromCaptor.allValues).containsExactly(expectedFrom, expectedFrom, expectedFrom)
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_EnsureHistoryTrimsAndDedupesAssetIds() {
            // Caller may ship duplicates, padded, or blank entries (e.g. portfolio with same
            // asset across currencies). The endpoint must only schedule unique non-blank IDs and
            // report the cleaned count in `scheduled`.
            val body =
                """{"assetIds":["asset-1","  asset-1","asset-2"," ",""],"fromDate":"2020-01-01"}"""

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .post("/prices/ensure-history")
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                            .content(body)
                    ).andExpect(MockMvcResultMatchers.status().isOk)
                    .andReturn()
                    .response.contentAsString

            assertThat(json).contains("\"scheduled\":2")
            val cleanCaptor = argumentCaptor<String>()
            org.mockito.Mockito
                .verify(priceBackfillCoordinator, org.mockito.Mockito.times(2))
                .scheduleBackfill(cleanCaptor.capture(), any())
            assertThat(cleanCaptor.allValues).containsExactlyInAnyOrder("asset-1", "asset-2")
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_NoBackfillScheduledWhenCachedRangeCoversRequest() {
            // Both ends are covered: the earliest cached price is already before
            // the requested `from` plus the retry buffer, and the latest is
            // current. Nothing to fill, no async schedule.
            val today = LocalDate.now()
            val from = today.minusMonths(12)
            val to = today
            // Dense series: a two-point fixture would now read as one long hole.
            val history =
                dailySeries(from.minusDays(30), today)
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to)).thenReturn(history)

            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .get("/prices/{assetId}/history", asset.id)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .with(
                            SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                        ).contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andExpect(MockMvcResultMatchers.status().isOk)

            org.mockito.Mockito
                .verify(priceBackfillCoordinator, org.mockito.Mockito.never())
                .scheduleBackfill(any(), any())
            org.mockito.Mockito
                .verify(marketDataService, org.mockito.Mockito.never())
                .backFill(any<String>(), any())
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_PriceHistoryReturnsEmptyWhenBackfillFails() {
            // Cache miss path: backFill throws, controller must catch and return the empty initial.
            val from = LocalDate.of(2024, 1, 1)
            val to = LocalDate.of(2024, 1, 3)
            `when`(assetFinder.find(asset.id)).thenReturn(asset)
            `when`(marketDataRepo.findPriceHistory(asset.id, from, to)).thenReturn(emptyList())
            org.mockito.Mockito
                .doThrow(RuntimeException("provider unavailable"))
                .`when`(marketDataService)
                .backFill(eq(asset.id), any())

            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get("/prices/{assetId}/history", asset.id)
                            .param("from", from.toString())
                            .param("to", to.toString())
                            .with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(MockMvcResultMatchers.status().isOk)
                    .andReturn()
                    .response.contentAsString
            val response = objectMapper.readValue<PriceHistoryResponse>(json)
            assertThat(response.prices).isEmpty()
        }

        @Test
        @Tag("wiremock")
        @WithMockUser(
            username = "test-user",
            roles = [AuthConstants.USER]
        )
        fun is_ValuationRequestHydratingAssets() {
            val json =
                mockMvc
                    .perform(
                        MockMvcRequestBuilders
                            .get(
                                "/prices/{marketCode}/{assetCode}",
                                asset.market.code,
                                asset.code
                            ).with(
                                SecurityMockMvcRequestPostProcessors.jwt().jwt(mockAuthConfig.getUserToken())
                            ).contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andExpect(
                        MockMvcResultMatchers.status().isOk
                    ).andExpect(
                        MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                    ).andReturn()
                    .response.contentAsString
            val (priceResponse) = objectMapper.readValue<PriceResponse>(json)
            assertThat(priceResponse).isNotNull.hasSize(1)
            assertThat(priceResponse.iterator().next())
                .hasFieldOrProperty("asset.id")
                .hasFieldOrPropertyWithValue(
                    "asset.market.code",
                    asset.market.code
                ).hasFieldOrPropertyWithValue(
                    "priceDate",
                    priceDate
                ).hasFieldOrPropertyWithValue(
                    "open",
                    mockPrice
                )
        }
    }