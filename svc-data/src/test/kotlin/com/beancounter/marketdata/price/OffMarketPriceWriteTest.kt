package com.beancounter.marketdata.price

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.SystemUser
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetAccessControl
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.LocalDate

/**
 * Writing an off-market price over HTTP: only the asset's owner may, and never for a
 * date that has not arrived.
 */
@SpringMvcDbTest
internal class OffMarketPriceWriteTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @Autowired
    private lateinit var marketDataRepo: MarketDataRepo

    @Autowired
    private lateinit var dateUtils: DateUtils

    @MockitoBean
    private lateinit var cacheInvalidationProducer: CacheInvalidationProducer

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private fun login(id: String): SystemUser {
        val user = SystemUser(id = id, email = "$id@test.com")
        mockAuthConfig.login(user, registration)
        return user
    }

    private fun account(
        owner: SystemUser,
        code: String
    ): Asset =
        assetService
            .handle(AssetRequest(mapOf(code to AssetInput.toAccount(USD, code, "Account $code", owner.id))))
            .data
            .getValue(code)

    private fun write(
        caller: SystemUser,
        asset: Asset,
        date: LocalDate
    ): ResultActions =
        mockMvc.perform(
            post("/prices/write")
                .with(jwt().jwt(mockAuthConfig.getUserToken(caller)))
                .with(csrf())
                .content("""{"assetId":"${asset.id}","date":"$date","closePrice":125.50}""")
                .contentType(APPLICATION_JSON)
        )

    private fun storedValuedAt(asset: Asset): LocalDate? = assetRepository.findById(asset.id).get().valuedAt

    @Test
    fun `should write the price and stamp the asset when its owner writes`() {
        val owner = login("write-owner")
        val asset = account(owner, "WRITE-OWNER")
        val priceDate = dateUtils.date.minusDays(1)

        write(owner, asset, priceDate)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data[0].close").value(125.50))

        assertThat(marketDataRepo.findByAssetIdAndPriceDate(asset.id, priceDate)).isPresent
        assertThat(storedValuedAt(asset)).isEqualTo(priceDate)
    }

    @Test
    fun `should reject a write to another user's asset and store nothing`() {
        val owner = login("write-victim")
        val asset = account(owner, "WRITE-VICTIM")
        val intruder = login("write-intruder")
        val priceDate = dateUtils.date.minusDays(1)
        Mockito.clearInvocations(cacheInvalidationProducer)

        write(intruder, asset, priceDate)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value(AssetAccessControl.NOT_OWNED))

        assertThat(marketDataRepo.findByAssetIdAndPriceDate(asset.id, priceDate)).isEmpty
        assertThat(storedValuedAt(asset)).isNull()
        assertThat(Mockito.mockingDetails(cacheInvalidationProducer).invocations).isEmpty()
    }

    @Test
    fun `should reject a price dated after today and store nothing`() {
        val owner = login("write-future")
        val asset = account(owner, "WRITE-FUTURE")
        // Two days ahead is the future in every zone, whatever the hour.
        val future = dateUtils.date.plusDays(2)

        write(owner, asset, future).andExpect(status().isBadRequest)

        assertThat(marketDataRepo.findByAssetIdAndPriceDate(asset.id, future)).isEmpty
        assertThat(storedValuedAt(asset)).isNull()
    }
}