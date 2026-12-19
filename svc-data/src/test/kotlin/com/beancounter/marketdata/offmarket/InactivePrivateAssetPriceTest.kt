package com.beancounter.marketdata.offmarket

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.PriceAsset
import com.beancounter.common.contracts.PriceRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.Status
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.price.MarketDataService
import com.beancounter.marketdata.price.OffMarketPrices
import com.beancounter.marketdata.providers.custom.PrivateMarketDataProvider
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Inactive means "no longer restated" for an owner's private asset, never "worthless": the
 * price request a valuation makes still returns its stored price. An inactive public asset
 * (a delisting) is still left out, so no provider is asked for it.
 */
@SpringMvcDbTest
class InactivePrivateAssetPriceTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @Autowired
    private lateinit var marketDataService: MarketDataService

    @Autowired
    private lateinit var offMarketPrices: OffMarketPrices

    @Autowired
    private lateinit var dateUtils: DateUtils

    private val priceDate: LocalDate
        get() = dateUtils.date.minusDays(1)

    private fun fund(
        owner: SystemUser,
        code: String,
        status: Status
    ): Asset {
        val created =
            assetService
                .handle(
                    AssetRequest(
                        mapOf(
                            code to
                                AssetInput(
                                    market = PrivateMarketDataProvider.ID,
                                    code = code,
                                    name = code,
                                    currency = USD.code,
                                    category = AssetCategory.MUTUAL_FUND,
                                    owner = owner.id
                                )
                        )
                    )
                ).data
                .getValue(code)
        offMarketPrices.record(created.id, priceDate, PRICE)
        val stored = assetRepository.findById(created.id).orElseThrow()
        stored.status = status
        return assetRepository.saveAndFlush(stored)
    }

    private fun closes(asset: Asset): List<BigDecimal> =
        marketDataService
            .getPriceResponse(PriceRequest(priceDate.toString(), listOf(PriceAsset(asset))))
            .data
            .filter { it.asset.id == asset.id }
            .map { it.close }

    @Test
    fun `should return the stored price of an inactive private fund`() {
        val owner = SystemUser(id = "inactive-fund-owner", email = "inactive-fund-owner@test.com")
        mockAuthConfig.login(owner, registration)
        val active = fund(owner, "FUND-ACTIVE", Status.Active)
        val inactive = fund(owner, "FUND-INACTIVE", Status.Inactive)

        assertThat(closes(active)).hasSize(1).allSatisfy { assertThat(it).isEqualByComparingTo(PRICE) }
        assertThat(closes(inactive)).hasSize(1).allSatisfy { assertThat(it).isEqualByComparingTo(PRICE) }
    }

    @Test
    fun `should return no price for an inactive public equity`() {
        val delisted =
            assetRepository.save(
                Asset(code = "INACT-EQ", id = "inact-eq", market = NASDAQ, status = Status.Inactive)
            )

        assertThat(closes(delisted)).isEmpty()
    }

    private companion object {
        val PRICE: BigDecimal = BigDecimal("12.50")
    }
}