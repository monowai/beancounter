package com.beancounter.marketdata.assets

import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.markets.MarketService
import com.beancounter.marketdata.price.MarketDataService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean

@SpringMvcDbTest
class AssetsTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    lateinit var marketService: MarketService

    @Autowired
    lateinit var marketDataService: MarketDataService

    @Test
    fun `resolveAssets should return PriceRequest with resolved assets`() {
        val aapl = "AAPL"
        val googl = "GOOGL"
        val assets =
            assetService.handle(
                AssetRequest(
                    mapOf(
                        aapl to
                            AssetInput(
                                NASDAQ.code,
                                aapl,
                                name = "Apple Inc."
                            ),
                        googl to
                            AssetInput(
                                NASDAQ.code,
                                googl,
                                name = "Alphabet Inc."
                            )
                    )
                )
            )
        val priceAssets =
            listOf(
                PriceAsset(
                    NASDAQ.code,
                    "AAPL",
                    assetId = assets.data[aapl]!!.id
                ),
                PriceAsset(
                    NASDAQ.code,
                    "GOOGL",
                    assetId = assets.data[googl]!!.id
                )
            )
        val priceRequest = PriceRequest(assets = priceAssets)

        val result = assetService.resolveAssets(priceRequest)

        assertThat(result.assets).hasSize(2)
        assertThat(result.assets[0].resolvedAsset)
            .isNotNull
            .hasNoNullFieldsOrPropertiesExcept(
                "systemUser",
                "priceSymbol",
                "reportCategory",
                "sector",
                "industry",
                "expectedReturnRate",
                "classificationCheckedAt",
                "compositeFigi",
                "institutionId",
                "valuedAt",
                "valuationOrder"
            )
        assertThat(result.assets[1].resolvedAsset)
            .isNotNull
            .hasNoNullFieldsOrPropertiesExcept(
                "systemUser",
                "priceSymbol",
                "reportCategory",
                "sector",
                "industry",
                "expectedReturnRate",
                "classificationCheckedAt",
                "compositeFigi",
                "institutionId",
                "valuedAt",
                "valuationOrder"
            )

        // val byProviders = ProviderUtils().splitProviders(priceRequest.assets)
    }

    @Test
    fun `resolveAssets falls back to market and code when assetId blank`() {
        // DATA-4G regression: callers such as svc-agent's getCurrentPrice
        // tool only know the market + ticker, never the internal assetId.
        // Resolution must succeed via findLocally(market, code) so the
        // pipeline does not fabricate a phantom Asset(id=code).
        val msft = "MSFT"
        assetService.handle(
            AssetRequest(
                mapOf(
                    msft to
                        AssetInput(
                            NASDAQ.code,
                            msft,
                            name = "Microsoft Corp."
                        )
                )
            )
        )
        val priceRequest =
            PriceRequest(
                assets = listOf(PriceAsset(market = NASDAQ.code, code = msft))
            )

        val result = assetService.resolveAssets(priceRequest)

        assertThat(result.assets).hasSize(1)
        assertThat(result.assets[0].resolvedAsset)
            .isNotNull
            .extracting("code", "market.code")
            .containsExactly(msft, NASDAQ.code)
    }

    @Test
    fun `resolveAssets leaves resolvedAsset null when asset unknown`() {
        // Unknown ticker — no DB row, no phantom. resolvedAsset stays null
        // so splitProviders drops the entry rather than crashing later.
        val priceRequest =
            PriceRequest(
                assets = listOf(PriceAsset(market = NASDAQ.code, code = "NEVER_LISTED"))
            )

        val result = assetService.resolveAssets(priceRequest)

        assertThat(result.assets).hasSize(1)
        assertThat(result.assets[0].resolvedAsset).isNull()
    }
}