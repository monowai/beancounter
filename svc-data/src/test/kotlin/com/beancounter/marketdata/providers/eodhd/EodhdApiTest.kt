package com.beancounter.marketdata.providers.eodhd

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.beancounter.auth.AutoConfigureMockAuth
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.model.Market
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.marketdata.Constants.Companion.AAPL
import com.beancounter.marketdata.Constants.Companion.MSFT
import com.beancounter.marketdata.MarketDataBoot
import com.beancounter.marketdata.providers.eodhd.EodhdPriceService.Companion.ID
import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.github.tomakehurst.wiremock.http.Fault
import com.github.tomakehurst.wiremock.junit5.WireMockExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.cache.CacheManager
import org.springframework.core.io.ClassPathResource
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal
import java.time.LocalDate

/**
 * EODHD provider tests using WireMock.
 */
@SpringBootTest(classes = [MarketDataBoot::class])
@ActiveProfiles("h2db", "eodhd")
@AutoConfigureMockAuth
internal class EodhdApiTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var cacheManager: CacheManager

    @Autowired
    private lateinit var eodhdPriceService: EodhdPriceService

    @Autowired
    private lateinit var eodhdAssetSearch: EodhdAssetSearch

    // Reset between tests so per-test stub/verify counters don't bleed into
    // siblings — the bulk-routing tests register `/api/eod-bulk-last-day/US`
    // stubs that would otherwise carry over and turn the per-symbol 404 test
    // into a bulk-path test.
    @AfterEach
    fun resetWireMock() {
        WireMock.reset()
        cacheManager.getCache("eodhd.asset.split")?.clear()
    }

    @Test
    fun `returns priced market data for a US symbol`() {
        stubEod("AAPL.US", "mock/eodhd/AAPL-US.json")

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(AAPL))
                )
            )

        assertThat(result).hasSize(1)
        val md = result.first()
        assertThat(md.asset).isEqualTo(AAPL)
        assertThat(md.source).isEqualTo(ID)
        assertThat(md.close).isEqualByComparingTo(BigDecimal("237.33"))
        assertThat(md.open).isEqualByComparingTo(BigDecimal("234.81"))
    }

    @Test
    fun `routes LON symbols via the LSE exchange suffix`() {
        // BARC on the London Stock Exchange — confirms the `LON → LSE` alias
        // produces `BARC.LSE`, the EODHD ticker for Barclays.
        val barc = getTestAsset(Market("LON"), "BARC")
        stubEod("BARC.LSE", "mock/eodhd/BARC-LON.json")

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(barc))
                )
            )

        assertThat(result).hasSize(1)
        assertThat(result.first().close).isEqualByComparingTo(BigDecimal("274.85"))
        assertThat(result.first().source).isEqualTo(ID)
    }

    @Test
    fun `backFill streams historical EOD rows for the requested asset`() {
        // Exercises EodhdPriceService.backFill → EodhdProxy.getHistory → EodhdGateway.getHistory
        // end-to-end. The history fixture carries two trading days; both should round-trip.
        stubEod("AAPL.US", "mock/eodhd/AAPL-US-history.json")

        val result = eodhdPriceService.backFill(AAPL)

        assertThat(result.data).hasSize(2)
        val byDate = result.data.associateBy { it.priceDate.toString() }
        assertThat(byDate["2024-11-29"]?.close).isEqualByComparingTo(BigDecimal("237.33"))
        assertThat(byDate["2024-11-27"]?.close).isEqualByComparingTo(BigDecimal("234.93"))
        result.data.forEach { md -> assertThat(md.source).isEqualTo(ID) }
    }

    @Test
    fun `provider metadata exposes EODHD identity and the configured allowlist`() {
        // Cheap surface checks for MarketDataPriceProvider plumbing. The h2db/eodhd test
        // profile sets markets to "NASDAQ,AMEX,NYSE,LON" so US-aliased and LON markets are
        // supported while APAC markets fall through to other providers.
        assertThat(eodhdPriceService.getId()).isEqualTo(ID)
        assertThat(eodhdPriceService.isApiSupported()).isTrue
        assertThat(eodhdPriceService.isMarketSupported(Market("NASDAQ"))).isTrue
        assertThat(eodhdPriceService.isMarketSupported(Market("LON"))).isTrue
        assertThat(eodhdPriceService.isMarketSupported(Market("ASX"))).isFalse
    }

    @Test
    fun `getDate resolves a previous-close date for the requested market`() {
        // Smoke-tests the EodhdConfig.getMarketDate plumbing — non-null, ISO format, no throw.
        val date =
            eodhdPriceService.getDate(
                Market("NASDAQ"),
                PriceRequest("2024-11-29", emptyList())
            )

        assertThat(date).isNotNull
        assertThat(date.toString()).matches("\\d{4}-\\d{2}-\\d{2}")
    }

    @Test
    fun `multi-symbol batch routes through the bulk last-day endpoint`() {
        // Regression: pre-bulk implementation hit `/api/eod/{symbol}` once per asset,
        // taking ~1s × N round-trips on the cold-cache PortfolioValuationSchedule
        // fan-out. Bulk endpoint collapses N requests to 1; this asserts the routing
        // change holds AND both symbols' prices come back mapped to the right assets.
        val body = ClassPathResource("mock/eodhd/bulk-US-AAPL-MSFT.json").file.readText()
        wireMock.stubFor(
            get(urlPathEqualTo(BULK_LAST_DAY_US))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(body)
                        .withStatus(200)
                )
        )

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(AAPL), PriceAsset(MSFT))
                )
            )

        // Bulk endpoint called once with both symbols and the requested date as query params.
        WireMock.verify(
            1,
            getRequestedFor(urlPathEqualTo(BULK_LAST_DAY_US))
                .withQueryParam("symbols", equalTo("AAPL.US,MSFT.US"))
                .withQueryParam("date", equalTo("2024-11-29"))
        )

        // Per-symbol fallback path NOT exercised.
        WireMock.verify(0, getRequestedFor(urlPathEqualTo("/api/eod/AAPL.US")))
        WireMock.verify(0, getRequestedFor(urlPathEqualTo("/api/eod/MSFT.US")))

        assertThat(result).hasSize(2)
        val byCode = result.associateBy { it.asset.code }
        assertThat(byCode["AAPL"]?.close).isEqualByComparingTo(BigDecimal("237.33"))
        assertThat(byCode["MSFT"]?.close).isEqualByComparingTo(BigDecimal("423.46"))
        result.forEach { md -> assertThat(md.source).isEqualTo(ID) }
    }

    @Test
    fun `missing symbol in bulk response yields a zero-close row for parity with per-symbol path`() {
        // Bulk response only carries AAPL — MSFT was requested but EODHD omitted it
        // (delisted, bad symbol, weekend). The adapter must still emit a row for MSFT
        // so downstream callers see every requested asset, matching per-symbol behaviour.
        val body = """[
            {
              "code": "AAPL",
              "exchange_short_name": "US",
              "date": "2024-11-29",
              "open": 234.81,
              "high": 237.81,
              "low": 233.97,
              "close": 237.33,
              "adjusted_close": 237.33,
              "volume": 28481377
            }
        ]"""
        wireMock.stubFor(
            get(urlPathEqualTo(BULK_LAST_DAY_US))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(body)
                        .withStatus(200)
                )
        )

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(AAPL), PriceAsset(MSFT))
                )
            )

        assertThat(result).hasSize(2)
        val byCode = result.associateBy { it.asset.code }
        assertThat(byCode["AAPL"]?.close).isEqualByComparingTo(BigDecimal("237.33"))
        assertThat(byCode["MSFT"]?.close).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `404 on one symbol does not abort the whole batch`() {
        // Regression: a single Ticker-Not-Found used to propagate
        // HttpClientErrorException out of EodhdPriceService.getMarketData
        // and abort every other symbol in the same valuation cycle.
        wireMock.stubFor(
            get(urlPathEqualTo("/api/eod/MSFT.US"))
                .willReturn(aResponse().withStatus(404).withBody("Ticker Not Found."))
        )
        stubEod("AAPL.US", "mock/eodhd/AAPL-US.json")

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(MSFT), PriceAsset(AAPL))
                )
            )

        assertThat(result).hasSize(1)
        assertThat(result.first().asset).isEqualTo(AAPL)
        assertThat(result.first().close).isEqualByComparingTo(BigDecimal("237.33"))
        assertThat(result.first().source).isEqualTo(ID)
    }

    @Test
    fun `should adjust the close for the splits after it, and not for dividends`() {
        // 499.23 on the last day before a 4-for-1 split. EODHD's own adjusted close, 121.40, also takes
        // off the dividends paid since, which growth counts when they are paid.
        stubEod("AAPL.US", "mock/eodhd/AAPL-US-split.json")
        stubSplits(
            """[{"date":"2014-06-09","split":"7.000000/1.000000"},{"date":"2020-08-31","split":"4.000000/1.000000"}]"""
        )

        val priced = eodhdPriceService.getMarketData(PriceRequest("2020-08-28", listOf(PriceAsset(AAPL))))
        val backFilled = eodhdPriceService.backFill(AAPL).data

        assertThat(priced.map { it.close } + backFilled.map { it.close })
            .hasSize(2)
            .allSatisfy { assertThat(it).isEqualByComparingTo("124.8075") }
    }

    @Test
    fun `should leave out a price whose splits cannot be read`() {
        stubEod("AAPL.US", "mock/eodhd/AAPL-US-split.json")

        val priced = eodhdPriceService.getMarketData(PriceRequest("2020-08-28", listOf(PriceAsset(AAPL))))

        assertThat(priced).isEmpty()
    }

    @Test
    fun `should leave out only the price whose split makes no sense`() {
        stubEod("AAPL.US", "mock/eodhd/AAPL-US-split.json")
        stubEod("MSFT.US", "mock/eodhd/no-data.json")
        stubSplits("""[{"date":"2020-08-31","split":"none"}]""")

        val priced =
            eodhdPriceService.getMarketData(PriceRequest("2020-08-28", listOf(PriceAsset(AAPL), PriceAsset(MSFT))))

        assertThat(priced.map { it.asset.code }).containsExactly(MSFT.code)
    }

    @Test
    fun `returns a zero-close row when EODHD has no data for the symbol`() {
        stubEod("MSFT.US", "mock/eodhd/no-data.json")

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(MSFT))
                )
            )

        assertThat(result).hasSize(1)
        assertThat(result.first().close).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(result.first().source).isEqualTo(ID)
    }

    @Test
    fun `searchAssets surfaces EODHD search hits end-to-end`() {
        // Covers EodhdAssetSearch.searchAssets → EodhdProxy.searchAssets → EodhdGateway
        // through the real RestClient + WireMock, so all three layers see actual HTTP traffic
        // instead of unit-level mocks.
        val body = ClassPathResource("mock/eodhd/search-HYSA.json").file.readText()
        wireMock.stubFor(
            get(urlPathEqualTo("/api/search/HYSA"))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(body)
                        .withStatus(200)
                )
        )

        val results = eodhdAssetSearch.searchAssets("HYSA", "US")

        assertThat(results).hasSize(1)
        val hit = results.first()
        assertThat(hit.symbol).isEqualTo("HYSA")
        assertThat(hit.market).isEqualTo("US")
        assertThat(hit.currency).isEqualTo("USD")
        assertThat(hit.type).isEqualTo("ETF")
    }

    @Test
    fun `non-array bulk error body falls back to per-symbol instead of aborting the batch`() {
        // Regression POSITION-2F: a symbol on the wrong exchange (e.g. a LON-listed
        // ETF tagged US) makes EODHD return an error OBJECT, not the expected array.
        // RestClient then throws "Error while extracting response for type
        // [EodhdBulkPrice[]]" — NOT an HttpClientErrorException, so the old catch
        // missed it and the entire valuation 500'd, zeroing every portfolio in the
        // cycle. Must fall back to per-symbol so good symbols still resolve.
        wireMock.stubFor(
            get(urlPathEqualTo(BULK_LAST_DAY_US))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody("""{"code":"NOT_FOUND","message":"Symbols not found"}""")
                        .withStatus(200)
                )
        )
        stubEod("AAPL.US", "mock/eodhd/AAPL-US.json")
        stubEod("MSFT.US", "mock/eodhd/no-data.json")

        val result =
            eodhdPriceService.getMarketData(
                PriceRequest(
                    "2024-11-29",
                    listOf(PriceAsset(AAPL), PriceAsset(MSFT))
                )
            )

        // Bulk parse failed → per-symbol fallback exercised, batch not aborted.
        WireMock.verify(getRequestedFor(urlPathEqualTo("/api/eod/AAPL.US")))
        assertThat(result).hasSize(2)
        val byCode = result.associateBy { it.asset.code }
        assertThat(byCode["AAPL"]?.close).isEqualByComparingTo(BigDecimal("237.33"))
        assertThat(byCode["MSFT"]?.close).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `bulk I-O failure with failing per-symbol fallback logs one summary not per-symbol warnings`() {
        // Bulk endpoint and both per-symbol endpoints drop the connection (transient I/O —
        // e.g. a DNS/connection blip during the refresh burst). Bulk fails, falls back to
        // per-symbol, every per-symbol call also fails. This must emit ONE batch-summary
        // WARN, not one WARN per symbol — the burst previously logged ~50 identical lines.
        wireMock.stubFor(
            get(urlPathEqualTo(BULK_LAST_DAY_US))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )
        wireMock.stubFor(
            get(urlPathEqualTo("/api/eod/AAPL.US"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )
        wireMock.stubFor(
            get(urlPathEqualTo("/api/eod/MSFT.US"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        )

        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(EodhdDailyPrices::class.java) as Logger
        logger.addAppender(appender)
        try {
            val result =
                eodhdPriceService.getMarketData(
                    PriceRequest(
                        "2024-11-29",
                        listOf(PriceAsset(AAPL), PriceAsset(MSFT))
                    )
                )
            assertThat(result).isEmpty()
        } finally {
            logger.detachAppender(appender)
        }

        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertThat(warnings.filter { it.contains("per-symbol fallback") })
            .describedAs("one batch summary covering all failed symbols")
            .hasSize(1)
        assertThat(warnings.filter { it.contains("EODHD error for ") })
            .describedAs("no per-symbol warnings")
            .isEmpty()
    }

    @Test
    fun `quote returns the delayed live price with provider change`() {
        stubRealTime(
            "AAPL.US",
            200,
            """
            {"code":"AAPL.US","timestamp":1727640000,"gmtoffset":0,"open":229.52,
             "high":229.65,"low":223.74,"close":227.79,"volume":37000000,
             "previousClose":227.52,"change":0.27,"change_p":0.1187}
            """.trimIndent()
        )

        val quote = eodhdPriceService.getQuote(AAPL)

        assertThat(quote).isNotNull
        assertThat(quote!!.source).isEqualTo(ID)
        assertThat(quote.close).isEqualByComparingTo(BigDecimal("227.79"))
        assertThat(quote.previousClose).isEqualByComparingTo(BigDecimal("227.52"))
        assertThat(quote.change).isEqualByComparingTo(BigDecimal("0.27"))
        // EODHD's change_p is a percentage; BC stores change as a fraction.
        assertThat(quote.changePercent).isEqualByComparingTo(BigDecimal("0.001187"))
        // 1727640000 = 2024-09-29 20:00 UTC = 16:00 US/Eastern.
        assertThat(quote.priceDate).isEqualTo(LocalDate.of(2024, 9, 29))
    }

    @Test
    fun `quotes for several assets come from one request`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/api/real-time/AAPL.US"))
                .withQueryParam("s", equalTo("MSFT.US"))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(
                            """
                            [{"code":"AAPL.US","timestamp":1727640000,"close":227.79,"previousClose":227.52,
                              "change":0.27,"change_p":0.1187},
                             {"code":"MSFT.US","timestamp":1727640000,"close":"NA","previousClose":"NA",
                              "change":"NA","change_p":"NA"}]
                            """.trimIndent()
                        ).withStatus(200)
                )
        )

        val quotes = eodhdPriceService.getQuotes(listOf(AAPL, MSFT))

        // MSFT has no live price, so only AAPL is quoted.
        assertThat(quotes.keys).containsExactly(AAPL.id)
        assertThat(quotes.getValue(AAPL.id).close).isEqualByComparingTo(BigDecimal("227.79"))
        assertThat(quotes.getValue(AAPL.id).changePercent).isEqualByComparingTo(BigDecimal("0.001187"))
        wireMock.verify(1, getRequestedFor(urlPathMatching("/api/real-time/.*")))
    }

    @Test
    fun `quotes reach every asset that shares a symbol`() {
        stubRealTime(
            "AAPL.US",
            200,
            """{"code":"AAPL.US","timestamp":1727640000,"close":227.79,"previousClose":227.52}"""
        )
        val twin = AAPL.copy(id = "aapl-twin")

        val quotes = eodhdPriceService.getQuotes(listOf(AAPL, twin))

        assertThat(quotes.keys).containsExactlyInAnyOrder(AAPL.id, twin.id)
    }

    @Test
    fun `quotes are empty when the batch request fails`() {
        wireMock.stubFor(
            get(urlPathEqualTo("/api/real-time/AAPL.US"))
                .willReturn(aResponse().withStatus(403).withBody("""{"message":"Forbidden"}"""))
        )

        assertThat(eodhdPriceService.getQuotes(listOf(AAPL, MSFT))).isEmpty()
    }

    @Test
    fun `quote is null when the plan has no live data entitlement`() {
        stubRealTime("AAPL.US", 403, """{"message":"Forbidden"}""")

        assertThat(eodhdPriceService.getQuote(AAPL)).isNull()
    }

    @Test
    fun `quote is null when EODHD has no live price for the symbol`() {
        stubRealTime(
            "AAPL.US",
            200,
            """
            {"code":"AAPL.US","timestamp":"NA","gmtoffset":0,"open":"NA","high":"NA",
             "low":"NA","close":"NA","volume":"NA","previousClose":"NA","change":"NA","change_p":"NA"}
            """.trimIndent()
        )

        assertThat(eodhdPriceService.getQuote(AAPL)).isNull()
    }

    private fun stubRealTime(
        symbol: String,
        status: Int,
        body: String
    ) {
        wireMock.stubFor(
            get(urlPathEqualTo("/api/real-time/$symbol"))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(body)
                        .withStatus(status)
                )
        )
    }

    private fun stubSplits(body: String) {
        wireMock.stubFor(
            get(urlPathEqualTo("/api/splits/AAPL.US"))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(body)
                )
        )
    }

    private fun stubEod(
        symbol: String,
        fixturePath: String
    ) {
        val body = ClassPathResource(fixturePath).file.readText()
        wireMock.stubFor(
            get(urlPathEqualTo("/api/eod/$symbol"))
                .willReturn(
                    aResponse()
                        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .withBody(body)
                        .withStatus(200)
                )
        )
    }

    companion object {
        const val BULK_LAST_DAY_US = "/api/eod-bulk-last-day/US"

        @JvmField
        @RegisterExtension
        val wireMock: WireMockExtension =
            WireMockExtension
                .newInstance()
                .options(WireMockConfiguration.options().dynamicPort())
                .configureStaticDsl(true)
                .build()

        @JvmStatic
        @org.springframework.test.context.DynamicPropertySource
        fun wireMockProps(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            registry.add("wiremock.server.port") { wireMock.port }
        }
    }
}