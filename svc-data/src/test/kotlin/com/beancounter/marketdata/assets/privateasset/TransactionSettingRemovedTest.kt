package com.beancounter.marketdata.assets.privateasset

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.cache.CacheInvalidationProducer
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** An older page still sends and reads the setting to generate transactions, which nothing acts on. */
@SpringMvcDbTest
class TransactionSettingRemovedTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var cacheInvalidationProducer: CacheInvalidationProducer

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUserService: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Test
    fun `should take a request that sends the setting, and show it as off`() {
        val token = mockAuthConfig.login(SystemUser("setting", "setting@testing.com"), systemUserService)
        val flat =
            assetService
                .handle(AssetRequest(mapOf("FLAT" to AssetInput.toRealEstate(USD, "FLAT", "A flat", "setting"))))
                .data
                .getValue("FLAT")

        mockMvc
            .perform(
                post("/assets/config/${flat.id}")
                    .with(jwt().jwt(token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """{"monthlyRentalIncome": 1000, "transactionDayOfMonth": 15, "autoGenerateTransactions": true}"""
                    )
            ).andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.monthlyRentalIncome").value(1000))
            .andExpect(jsonPath("$.data.transactionDayOfMonth").value(1))
            .andExpect(jsonPath("$.data.autoGenerateTransactions").value(false))
    }
}