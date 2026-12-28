package com.beancounter.client.services

import com.beancounter.auth.TokenService
import com.beancounter.common.contracts.PortfolioResponse
import com.beancounter.common.contracts.PortfoliosRequest
import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Portfolio
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.time.LocalDate

/**
 * Client exposed Portfolio functions.
 */
@Service
class PortfolioServiceClient(
    @Qualifier("bcDataRestClient")
    private val restClient: RestClient,
    private val tokenService: TokenService
) {
    fun getPortfolioByCode(portfolioCode: String): Portfolio {
        val response =
            restClient
                .get()
                .uri("/portfolios/code/{code}", portfolioCode)
                .header(HttpHeaders.AUTHORIZATION, tokenService.bearerToken)
                .retrieve()
                .body<PortfolioResponse>()
        return getOrThrow(portfolioCode, response)
    }

    fun getPortfolioById(portfolioId: String): Portfolio = getPortfolioById(portfolioId, tokenService.bearerToken)

    fun getPortfolioById(
        portfolioId: String,
        bearerToken: String
    ): Portfolio {
        val response =
            restClient
                .get()
                .uri("/portfolios/{id}", portfolioId)
                .header(HttpHeaders.AUTHORIZATION, bearerToken)
                .retrieve()
                .body(PortfolioResponse::class.java)
        return getOrThrow(portfolioId, response)
    }

    /**
     * The portfolio, for a caller who means to change it or what is in it. As [getPortfolioById],
     * and refused when they may only view it. A service token may change any.
     */
    fun getWritablePortfolio(portfolioId: String): Portfolio {
        val response =
            restClient
                .get()
                .uri("/portfolios/{id}?forWrite=true", portfolioId)
                .header(HttpHeaders.AUTHORIZATION, tokenService.bearerToken)
                .retrieve()
                .body<PortfolioResponse>()
        return getOrThrow(portfolioId, response)
    }

    val portfolios: PortfoliosResponse
        get() =
            restClient
                .get()
                .uri("/portfolios")
                .header(HttpHeaders.AUTHORIZATION, tokenService.bearerToken)
                .retrieve()
                .body(PortfoliosResponse::class.java)
                ?: throw BusinessException("Failed to retrieve portfolios")

    /**
     * Get all portfolios in the system. Requires SYSTEM scope.
     * Used by scheduled jobs for system-wide portfolio valuation.
     */
    fun getAllPortfolios(bearerToken: String): PortfoliosResponse =
        restClient
            .get()
            .uri("/portfolios/all")
            .header(HttpHeaders.AUTHORIZATION, bearerToken)
            .retrieve()
            .body(PortfoliosResponse::class.java)
            ?: throw BusinessException("Failed to retrieve all portfolios")

    fun add(portfoliosRequest: PortfoliosRequest): PortfoliosResponse =
        restClient
            .post()
            .uri("/portfolios")
            .header(HttpHeaders.AUTHORIZATION, tokenService.bearerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .body(portfoliosRequest)
            .retrieve()
            .body(PortfoliosResponse::class.java)
            ?: throw BusinessException("Failed to add portfolios")

    fun getWhereHeld(
        assetId: String,
        tradeDate: LocalDate
    ): PortfoliosResponse =
        restClient
            .get()
            .uri("/portfolios/asset/{assetId}?asAt={tradeDate}", assetId, tradeDate.toString())
            .header(HttpHeaders.AUTHORIZATION, tokenService.bearerToken)
            .retrieve()
            .body<PortfoliosResponse>()
            ?: throw BusinessException("Failed to get where held")

    private fun getOrThrow(
        portfolioCode: String?,
        response: PortfolioResponse?
    ): Portfolio {
        if (response?.data == null) {
            throw BusinessException("Unable to find portfolio $portfolioCode")
        }
        return response.data
    }
}