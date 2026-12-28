package com.beancounter.position.valuation

import com.beancounter.auth.AutoConfigureMockAuth
import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.Assets
import com.beancounter.client.services.PortfolioServiceClient
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.Payload.Companion.DATA
import com.beancounter.common.contracts.PositionResponse
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.position.Constants
import com.beancounter.position.Constants.Companion.NASDAQ
import com.beancounter.position.Constants.Companion.hundred
import com.beancounter.position.Constants.Companion.twoK
import com.beancounter.position.StubbedTest
import com.beancounter.position.accumulation.Accumulator
import com.beancounter.position.hasAmount
import com.beancounter.position.irr.IrrCalculator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import java.math.BigDecimal
import java.util.Optional

private const val EBAY = "EBAY"

/**
 * Integration tests using mocked data from bc-data.
 */
@StubbedTest
@AutoConfigureMockAuth
internal class FxValuationMvcTests {
    @MockitoBean
    private lateinit var irrCalculator: IrrCalculator

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var accumulator: Accumulator

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var valuation: Valuation

    @Autowired
    private lateinit var assets: Assets

    @Autowired
    private lateinit var portfolioService: PortfolioServiceClient

    @MockitoSpyBean
    private lateinit var marketValueUpdateProducer: MarketValueUpdateProducer

    lateinit var token: Jwt

    @BeforeEach
    fun configure() {
        token = mockAuthConfig.login("user@testing.com")
    }

    private fun getPositions(asset: Asset): Positions {
        val trn =
            Trn(
                trnType = TrnType.BUY,
                asset = asset,
                quantity = hundred
            )
        trn.tradeAmount = twoK
        val portfolio = portfolioService.getPortfolioByCode(Constants.TEST)
        val positions =
            Positions(
                portfolio,
                asAt = "2019-10-18"
            )
        accumulator.accumulate(
            trn,
            positions
        )
        return positions
    }

    private fun getValuedPositions(asset: Asset): Positions {
        val positions = getPositions(asset)
        assertThat(positions).isNotNull
        assertThat(valuation).isNotNull
        valuation.value(positions)
        return positions
    }

    @Test
    fun is_MvcValuingPositions() {
        val asset = ebay
        assertThat(asset).hasFieldOrProperty("name")
        val positions = getPositions(asset)
        val positionResponse = PositionResponse(positions)
        assertThat(mockMvc).isNotNull
        val json =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post("/value")
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(token))
                        .contentType(MediaType.APPLICATION_JSON_VALUE)
                        .content(objectMapper.writeValueAsString(positionResponse))
                ).andExpect(MockMvcResultMatchers.status().isOk)
                .andExpect(
                    MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON_VALUE)
                ).andReturn()
                .response.contentAsString
        val fromJson =
            objectMapper.readValue(
                json,
                PositionResponse::class.java
            )
        assertThat(fromJson).isNotNull.hasFieldOrProperty(DATA)
        verify(marketValueUpdateProducer, never()).publish(any())
        val jsonPositions = fromJson.data
        assertThat(jsonPositions).isNotNull
        assertThat(jsonPositions.positions).hasSize(positions.positions.size)
        assertThat(jsonPositions.totals.keys)
            .contains(
                Position.In.BASE,
                Position.In.PORTFOLIO
            )
        var position: Position? = null
        for (key in jsonPositions.positions.keys) {
            position = jsonPositions.positions[key]
            assertThat(position!!.asset)
                .hasFieldOrPropertyWithValue(
                    "name",
                    asset.name
                )
        }
        assertThat(position).isNotNull
        val totalKey =
            jsonPositions.totals.keys
                .iterator()
                .next()
        val moneyValues = position!!.moneyValues[totalKey]
        assertThat(moneyValues!!.weight.compareTo(BigDecimal.ONE)).isEqualTo(0)
        val moneyTotal = jsonPositions.totals[totalKey]
        assertThat(moneyTotal)
            .hasAmount(
                "marketValue",
                moneyValues.marketValue
            )
    }

    private val ebay: Asset
        get() {
            val assetInputMap: MutableMap<String, AssetInput> = HashMap()
            assetInputMap["$EBAY:${NASDAQ.code}"] =
                AssetInput(
                    NASDAQ.code,
                    EBAY
                )
            val assetRequest = AssetRequest(assetInputMap)
            val assetResponse = assets.handle(assetRequest)
            assertThat(assetResponse!!.data).hasSize(1)
            return assetResponse.data["$EBAY:${NASDAQ.code}"] ?: error(
                "$EBAY Not Found. This should never happen"
            )
        }

    @Test
    fun is_MvcRestException() {
        val result =
            mockMvc
                .perform(
                    MockMvcRequestBuilders
                        .post("/value")
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString("{asdf}"))
                ).andExpect(MockMvcResultMatchers.status().is4xxClientError)
                .andReturn()
        val someException =
            Optional.ofNullable(result.resolvedException as HttpMessageNotReadableException)
        assertThat(someException.isPresent).isTrue
    }

    @Test
    fun is_MarketValuationCalculatedAsAt() {
        val asset = ebay

        // We need to have a Quantity in order to get the price, so create a position
        val positions = getValuedPositions(asset)
        val moneyValues =
            positions.getOrCreate(asset).getMoneyValues(
                Position.In.TRADE,
                asset.market.currency
            )
        assertThat(moneyValues)
            .hasAmount(
                "unrealisedGain",
                BigDecimal("8000.00")
            ).hasAmount(
                "marketValue",
                BigDecimal("10000.00")
            ).hasAmount(
                "totalGain",
                BigDecimal("8000.00")
            )
        // The price keeps the precision it was quoted at, so compare it numerically.
        assertThat(moneyValues.priceData.close).isEqualByComparingTo(BigDecimal("100.00"))
    }

    @Test
    fun is_AssetAndCurrencyHydratedFromValuationRequest() {
        val asset = ebay
        val positions = getValuedPositions(asset)
        val position = positions.getOrCreate(asset)
        assertThat(position)
            .hasFieldOrProperty("asset")
        assertThat(position.asset.market)
            .hasNoNullFieldsOrPropertiesExcept(
                "currencyId",
                "timezoneId",
                "enricher"
            )
        assertThat(position.moneyValues[Position.In.PORTFOLIO]!!.currency)
            .hasNoNullFieldsOrProperties()
        assertThat(position.moneyValues[Position.In.BASE]!!.currency)
            .hasNoNullFieldsOrProperties()
        assertThat(position.moneyValues[Position.In.TRADE]!!.currency)
            .hasNoNullFieldsOrProperties()
    }
}