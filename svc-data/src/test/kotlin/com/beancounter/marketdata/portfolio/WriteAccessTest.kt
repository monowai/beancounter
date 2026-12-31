package com.beancounter.marketdata.portfolio

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.TokenUtils
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.contracts.BrokerWithAccountsResponse
import com.beancounter.common.contracts.PositionMoveRequest
import com.beancounter.common.contracts.TrnRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.BrokerInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.input.TrustedTrnEvent
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.trn.io.TrnImportService
import com.beancounter.marketdata.trn.settlement.AutoSettleService
import com.beancounter.marketdata.utils.BcMvcHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Every endpoint that changes something asks for write access to the portfolio it belongs to. A
 * new endpoint fails here until it is listed: in [portfolioWrites] with a request that a view share
 * is refused, or in [notPortfolioWrites] with the reason it needs none.
 */
@SpringMvcDbTest
class WriteAccessTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var tokenUtils: TokenUtils

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private lateinit var handlerMapping: RequestMappingHandlerMapping

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    @Autowired
    private lateinit var portfolioRepository: PortfolioRepository

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var trnImportService: TrnImportService

    @Autowired
    private lateinit var autoSettleService: AutoSettleService

    private val day = LocalDate.of(2026, 1, 5)

    /** A registered user, with a portfolio of their own. */
    private inner class Holder {
        val token: Jwt = mockAuthConfig.getUserToken(SystemUser(email = "${UUID.randomUUID()}@testing.com"))
        val helper = BcMvcHelper(mockMvc, token).also { it.registerUser() }
        val own = portfolio()

        fun portfolio(): Portfolio =
            helper.portfolio(PortfolioInput("WA${UUID.randomUUID().toString().take(8)}".uppercase()))

        fun account(code: String): Asset =
            helper.asset(AssetRequest(AssetInput.toAccount(USD, code, code, owner = own.owner.id)))

        fun send(
            method: String,
            path: String,
            body: Any? = null
        ): MockHttpServletResponse = send(token, method, path, body)
    }

    private fun send(
        token: Jwt,
        method: String,
        path: String,
        body: Any? = null
    ): MockHttpServletResponse {
        val request = request(HttpMethod.valueOf(method), path).with(jwt().jwt(token))
        body?.let { request.content(objectMapper.writeValueAsBytes(it)).contentType(MediaType.APPLICATION_JSON) }
        return mockMvc.perform(request).andReturn().response
    }

    private lateinit var owner: Holder
    private lateinit var reader: Holder
    private lateinit var stranger: Holder
    private lateinit var shared: Portfolio
    private lateinit var cash: Asset
    private lateinit var settled: String
    private lateinit var proposed: String
    private lateinit var payslipPath: String
    private lateinit var readersBroker: String

    @BeforeEach
    fun configure() {
        owner = Holder()
        reader = Holder()
        stranger = Holder()
        shared = owner.portfolio()
        cash = owner.helper.asset(AssetRequest(AssetInput.toAccount(USD, "WABANK", "WABANK", owner = "")))
        settled = deposit(TrnStatus.SETTLED)
        proposed = deposit(TrnStatus.PROPOSED)
        val payslip = objectMapper.readTree(owner.send("POST", "/payslips", payslip()).contentAsString).path("data")
        payslipPath = "/payslips/${payslip.path("batch").asString()}/${payslip.path("payDate").asString()}"
        readersBroker =
            objectMapper
                .readValue(
                    reader.send("POST", "/brokers", BrokerInput(name = "Broker")).contentAsString,
                    BrokerWithAccountsResponse::class.java
                ).data.id
        share(reader, ShareAccessLevel.VIEW)
    }

    private fun share(
        with: Holder,
        level: ShareAccessLevel,
        portfolio: Portfolio = shared
    ) = portfolioShareRepository.save(
        PortfolioShare(
            portfolio = portfolio,
            sharedWith = with.own.owner,
            createdBy = portfolio.owner,
            accessLevel = level,
            status = ShareStatus.ACTIVE
        )
    )

    private fun deposit(status: TrnStatus): String {
        val response = owner.send("POST", "/trns", TrnRequest(shared.id, listOf(trn(status))))
        return objectMapper
            .readTree(response.contentAsString)
            .path("data")
            .path("trns")
            .first()
            .path("id")
            .asString()
    }

    private fun trn(status: TrnStatus = TrnStatus.SETTLED) =
        TrnInput(
            callerRef = CallerRef("TEST", "write-access", UUID.randomUUID().toString()),
            assetId = cash.id,
            cashAssetId = cash.id,
            trnType = TrnType.DEPOSIT,
            quantity = BigDecimal.TEN,
            price = BigDecimal.ONE,
            tradeAmount = BigDecimal.TEN,
            cashAmount = BigDecimal.TEN,
            tradeCurrency = USD.code,
            cashCurrency = USD.code,
            tradeDate = day,
            status = status
        )

    private fun payslip(portfolio: Portfolio = shared) =
        mapOf(
            "portfolioId" to portfolio.id,
            "cashAssetId" to cash.id,
            "tradeDate" to day.toString(),
            "grossSalary" to 1000
        )

    private fun account(vararg more: Pair<String, Any>) =
        mapOf("portfolioId" to shared.id, "cashAssetId" to cash.id, "currency" to USD.code) + more

    private fun transfer(
        from: Portfolio,
        to: Portfolio
    ) = mapOf(
        "fromPortfolioId" to from.id,
        "fromAssetId" to cash.id,
        "toPortfolioId" to to.id,
        "toAssetId" to cash.id,
        "sentAmount" to 5
    )

    /** What a write to [shared] sends, and the answer to a user who may only read it. */
    private inner class Write(
        val path: String,
        val body: Any? = null,
        val refusal: Int = 403
    )

    private val trns = "/trns/portfolio"

    private fun portfolioWrites(): Map<String, List<Write>> {
        val ids = mapOf("trnIds" to listOf(settled, proposed))
        val line = mapOf("id" to "1", "date" to day.toString(), "amount" to 1, "credit" to true)
        return mapOf(
            "PATCH /portfolios/{id}" to
                listOf(Write("/portfolios/${shared.id}", PortfolioInput(shared.code, "Changed"))),
            "DELETE /portfolios/{id}" to listOf(Write("/portfolios/${shared.id}")),
            "POST /portfolios/{sourceId}/merge/{targetId}" to
                listOf(
                    Write("/portfolios/${shared.id}/merge/${reader.own.id}"),
                    Write("/portfolios/${reader.own.id}/merge/${shared.id}")
                ),
            "POST /trns" to listOf(Write("/trns", TrnRequest(shared.id, listOf(trn())))),
            "PATCH /trns/{portfolioId}/{trnId}" to
                listOf(Write("/trns/${shared.id}/$settled", trn()), Write("/trns/${reader.own.id}/$settled", trn())),
            "DELETE /trns/{trnId}" to listOf(Write("/trns/$settled")),
            "DELETE /trns/portfolio/{portfolioId}" to listOf(Write("$trns/${shared.id}")),
            "POST /trns/move" to
                listOf(
                    Write("/trns/move", PositionMoveRequest(shared.id, reader.own.id, cash.id)),
                    Write("/trns/move", PositionMoveRequest(reader.own.id, shared.id, cash.id))
                ),
            "PATCH /trns/{trnId}/status" to listOf(Write("/trns/$settled/status", mapOf("status" to "PROPOSED"))),
            "POST /trns/portfolio/{portfolioId}/settle" to listOf(Write("$trns/${shared.id}/settle", ids)),
            "POST /trns/portfolio/{portfolioId}/unsettle" to listOf(Write("$trns/${shared.id}/unsettle", ids)),
            "POST /trns/import/csv" to listOf(Write("/trns/import/csv", mapOf("portfolioId" to shared.id))),
            "POST /cash/transfer" to
                listOf(
                    Write("/cash/transfer", transfer(shared, reader.own)),
                    Write("/cash/transfer", transfer(reader.own, shared))
                ),
            "POST /cash/statements/preview" to
                listOf(Write("/cash/statements/preview", account("lines" to listOf(line)))),
            "POST /cash/statements/commit" to
                listOf(Write("/cash/statements/commit", account("uploadId" to "u", "lines" to listOf(line)))),
            "PUT /cash/statements/{statementId}" to
                listOf(
                    Write("/cash/statements/s", account("closingDate" to day.toString(), "closingBalance" to 1))
                ),
            // A payslip is its owner's alone: no share finds it.
            "POST /payslips" to listOf(Write("/payslips", payslip(), 404)),
            "PUT /payslips/{batch}/{payDate}" to listOf(Write(payslipPath, payslip(reader.own), 404)),
            "POST /payslips/{batch}/{payDate}/settle" to listOf(Write("$payslipPath/settle", refusal = 404)),
            "DELETE /payslips/{batch}/{payDate}" to listOf(Write(payslipPath, refusal = 404)),
            // The next two are for the owner alone, and answer everyone else alike.
            "PUT /payslips/recurring" to
                listOf(Write("/payslips/recurring", payslip() - "tradeDate" + ("dayOfMonth" to 5), 400)),
            "POST /shares/invite" to
                listOf(
                    Write(
                        "/shares/invite",
                        mapOf("portfolioIds" to listOf(shared.id), "adviserEmail" to stranger.own.owner.email),
                        400
                    )
                ),
            "POST /brokers/reconcile/commit" to
                listOf(
                    Write(
                        "/brokers/reconcile/commit",
                        mapOf(
                            "portfolioId" to shared.id,
                            "brokerId" to readersBroker,
                            "uploadId" to "u",
                            "rows" to listOf(mapOf("assetId" to cash.id, "trnType" to "ADD", "quantity" to 1))
                        )
                    )
                )
        )
    }

    /** Why each needs no write access to a portfolio. */
    private val notPortfolioWrites: Map<String, Set<String>> =
        mapOf(
            "creates the caller's own portfolios" to
                setOf(
                    "POST /portfolios",
                    "POST /portfolios/import"
                ),
            "only reads" to
                setOf(
                    "POST /trns/query",
                    "POST /brokers/reconcile",
                    "POST /brokers/reconcile/held-since",
                    "POST /prices",
                    "POST /prices/bulk",
                    "POST /prices/live",
                    "POST /fx",
                    "POST /fx/bulk",
                    "POST /classifications/bulk"
                ),
            "deletes only what the caller recorded, and is refused when they cannot change each portfolio it is in" to
                setOf(
                    "DELETE /cash/statements/{statementId}"
                ),
            "changes only transactions in the caller's own portfolios" to
                setOf(
                    "POST /brokers/{id}/transfer",
                    "POST /trns/broker/{brokerId}/propose"
                ),
            "is for the two parties to a share" to
                setOf(
                    "POST /shares/request",
                    "POST /shares/{shareId}/accept",
                    "DELETE /shares/{shareId}",
                    "POST /resource-shares/invite",
                    "POST /resource-shares/request",
                    "POST /resource-shares/{shareId}/accept",
                    "DELETE /resource-shares/{shareId}"
                ),
            "deletes the caller's own assets, and is refused while a portfolio they cannot change uses one" to
                setOf(
                    "DELETE /offboard/account",
                    "DELETE /offboard/assets",
                    "DELETE /offboard/wealth",
                    "DELETE /assets/me/{assetId}"
                ),
            "an administrator closes another user's account, as that user could, or stores who is an administrator" to
                setOf(
                    "DELETE /admin/users/{id}",
                    "PUT /admin/users/{id}/admin",
                    "DELETE /admin/users/{id}/admin"
                ),
            "describes the caller's own assets, and changes no transaction in them, whoever holds them" to
                setOf(
                    "PATCH /assets/me/{assetId}",
                    "PUT /assets/{assetId}/account-number",
                    "POST /assets/config/{assetId}",
                    "DELETE /assets/config/{assetId}",
                    "POST /assets/valuations/confirm",
                    "PUT /assets/valuations/order",
                    "PUT /assets/{assetId}/account-number"
                ),
            "changes the caller's own account, portfolios, brokers and lists" to
                setOf(
                    "POST /register",
                    "PATCH /me",
                    "POST /auth",
                    "POST /api-keys/token",
                    "POST /me/api-keys",
                    "POST /me/api-keys/device",
                    "POST /me/api-keys/widget",
                    "DELETE /me/api-keys/current",
                    "DELETE /me/api-keys/{id}",
                    "DELETE /offboard/portfolios",
                    "DELETE /payslips/recurring",
                    "POST /brokers",
                    "PATCH /brokers/{id}",
                    "DELETE /brokers/{id}",
                    "POST /assets/me/import",
                    "POST /watchlist/items",
                    "PATCH /watchlist/items/{itemId}",
                    "DELETE /watchlist/items/{itemId}",
                    "DELETE /watchlist/alerts/{alertId}",
                    "POST /api/milestones/earn",
                    "POST /api/milestones/explore",
                    "POST /tax-rates",
                    "DELETE /tax-rates/{countryCode}"
                ),
            "changes prices and what is known of an asset, for everyone, and no transaction" to
                setOf(
                    "POST /assets",
                    "POST /assets/{assetId}/enrich",
                    "PATCH /assets/{assetId}/status",
                    "PATCH /assets/admin/{assetId}",
                    "DELETE /assets/admin/{assetId}",
                    "POST /assets/figi/backfill",
                    "POST /assets/price/refresh",
                    "POST /prices/write",
                    "POST /prices/{assetId}/events",
                    "POST /prices/{assetId}/repair-splits",
                    "POST /prices/ensure-history",
                    "POST /prices/backfill/{code}",
                    "POST /news/sentiment/refresh",
                    "POST /news/sentiment/market/refresh",
                    "POST /classifications/backfill",
                    "POST /classifications/refresh/equity",
                    "POST /classifications/refresh/etf",
                    "POST /classifications/refresh/{assetId}",
                    "POST /classifications/refresh/{market}/{code}",
                    "PUT /classifications/{assetId}",
                    "DELETE /classifications/sectors/{sectorCode}",
                    "POST /admin/accounting-types",
                    "PATCH /admin/accounting-types/{id}",
                    "DELETE /admin/accounting-types/{id}",
                    "POST /institutions",
                    "PATCH /institutions/{id}",
                    "DELETE /institutions/{id}",
                    "POST /institutions/{id}/merge"
                )
        )

    /** All that is in [shared], to compare before and after. */
    private fun contents(): List<Any?> {
        val portfolio = portfolioRepository.findById(shared.id).orElse(null)
        val trns =
            trnRepository
                .findAll()
                .filter { it.portfolio.id == shared.id }
                .map { listOf(it.id, it.status, it.quantity.toDouble(), it.tradeDate, it.cashAsset?.id).toString() }
        return listOf(portfolio?.name) + trns.sorted()
    }

    private fun mappings(): Set<String> {
        val changing = setOf(RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE)
        return handlerMapping.handlerMethods
            .filterValues { it.beanType.name.startsWith("com.beancounter") }
            .keys
            .flatMap { info ->
                info.methodsCondition.methods
                    .filter { it in changing }
                    .flatMap { method -> info.patternValues.map { "$method $it" } }
            }.toSet()
    }

    @Test
    fun `should list every endpoint that changes something`() {
        val listed = portfolioWrites().keys + notPortfolioWrites.values.flatten()

        assertThat(mappings()).containsExactlyInAnyOrderElementsOf(listed)
    }

    @Test
    fun `should refuse a view share every change to a portfolio`() {
        val before = contents()

        portfolioWrites().forEach { (endpoint, writes) ->
            writes.forEach { write ->
                val response = reader.send(endpoint.substringBefore(" "), write.path, write.body)
                assertThat(response.status).`as`("$endpoint: ${response.contentAsString}").isEqualTo(write.refusal)
                assertThat(contents()).`as`(endpoint).isEqualTo(before)
            }
        }
    }

    @Test
    fun `should not find a portfolio for a user it is not shared with`() {
        val before = contents()

        portfolioWrites().forEach { (endpoint, writes) ->
            writes.forEach { write ->
                val response = stranger.send(endpoint.substringBefore(" "), write.path, write.body)
                val expected = if (write.refusal == 403) 404 else write.refusal
                assertThat(response.status).`as`("$endpoint: ${response.contentAsString}").isEqualTo(expected)
                assertThat(contents()).`as`(endpoint).isEqualTo(before)
            }
        }
    }

    @Test
    fun `should say which portfolio cannot be changed`() {
        val response = reader.send("DELETE", "$trns/${shared.id}")

        assertThat(response.contentAsString).contains("You cannot change portfolio ${shared.code}")
    }

    @Test
    fun `should give a portfolio to change only to those who may change it`() {
        val adviser = Holder()
        share(adviser, ShareAccessLevel.FULL)
        val toView = "/portfolios/${shared.id}"
        val toChange = "$toView?forWrite=true"

        assertThat(listOf(reader, adviser).map { it.send("GET", toView).status }).containsOnly(200)
        assertThat(listOf(reader, adviser, stranger).map { it.send("GET", toChange).status })
            .containsExactly(403, 200, 404)
    }

    @Test
    fun `should let a full share change a portfolio but not delete it`() {
        val adviser = Holder()
        share(adviser, ShareAccessLevel.FULL)
        val ids = mapOf("trnIds" to listOf(proposed))
        // The cash account is the owner's, so its trades move only to a portfolio of the owner.
        val second = owner.portfolio()
        share(adviser, ShareAccessLevel.FULL, second)
        val changes =
            listOf(
                Triple("PATCH", "/portfolios/${shared.id}", PortfolioInput(shared.code, "Changed")),
                Triple("POST", "/trns", TrnRequest(shared.id, listOf(trn()))),
                Triple("PATCH", "/trns/${shared.id}/$settled", trn()),
                Triple("POST", "$trns/${shared.id}/settle", ids),
                Triple("POST", "$trns/${shared.id}/unsettle", ids),
                Triple("PATCH", "/trns/$settled/status", mapOf("status" to "PROPOSED")),
                Triple("POST", "/cash/transfer", transfer(shared, shared)),
                Triple("DELETE", "/trns/$proposed", null),
                Triple("POST", "/trns/move", PositionMoveRequest(shared.id, second.id, cash.id)),
                Triple("DELETE", "$trns/${shared.id}", null)
            )

        changes.forEach { (method, path, body) ->
            val response = adviser.send(method, path, body)
            assertThat(response.status).`as`("$method $path: ${response.contentAsString}").isEqualTo(200)
        }
        assertThat(contents()).containsExactly("Changed")
        assertThat(adviser.send("DELETE", "/portfolios/${shared.id}").status).isEqualTo(403)
        assertThat(adviser.send("POST", "/portfolios/${shared.id}/merge/${adviser.own.id}").status).isEqualTo(403)
        assertThat(contents()).containsExactly("Changed")
    }

    @Test
    fun `should let the owner merge a portfolio into one shared in full with them`() {
        val adviser = Holder()
        share(adviser, ShareAccessLevel.FULL)
        val source = adviser.own

        assertThat(adviser.send("POST", "/portfolios/${source.id}/merge/${shared.id}").status).isEqualTo(200)
        assertThat(portfolioRepository.findById(source.id)).isEmpty
    }

    @Test
    fun `should import and settle events when there is no caller`() {
        SecurityContextHolder.clearContext()
        val events = { trnRepository.findAll().filter { it.portfolio.id == shared.id && it.trnType == TrnType.SPLIT } }
        val split = trn(TrnStatus.PROPOSED).copy(trnType = TrnType.SPLIT)

        trnImportService.fromTrnRequest(TrustedTrnEvent(shared, trnInput = split))
        assertThat(events().map { it.status }).containsExactly(TrnStatus.PROPOSED)

        autoSettleService.autoSettleDueTransactions()
        assertThat(events().map { it.status }).containsExactly(TrnStatus.SETTLED)
    }

    @Test
    fun `should let a service account change any portfolio`() {
        val service = tokenUtils.getSystemToken(SystemUser("svc-client"))

        val changed = send(service, "PATCH", "/portfolios/${shared.id}", PortfolioInput(shared.code, "Changed"))
        val purged = send(service, "DELETE", "$trns/${shared.id}")
        val deleted = send(service, "DELETE", "/portfolios/${shared.id}")

        assertThat(listOf(changed, purged).map { it.status }).containsOnly(200)
        assertThat(deleted.status).isNotIn(403, 404)
    }

    @Test
    fun `should keep an asset that a portfolio the caller cannot change still uses`() {
        val adviser = Holder()
        val share = share(adviser, ShareAccessLevel.FULL)
        val traded = adviser.account("TRADED")
        val settlesTo = adviser.account("CASH")
        val use = trn().copy(assetId = traded.id, trnType = TrnType.ADD)
        assertThat(adviser.send("POST", "/trns", TrnRequest(shared.id, listOf(use))).status).isEqualTo(200)
        // As an older one can be: a cash account must be the portfolio owner's now.
        trnRepository.save(trnRepository.findById(settled).get().apply { cashAsset = settlesTo })
        portfolioShareRepository.save(share.copy(status = ShareStatus.REVOKED))
        val before = contents()

        listOf(
            "/assets/me/${traded.id}",
            "/assets/me/${settlesTo.id}",
            "/offboard/assets",
            "/offboard/wealth",
            "/offboard/account"
        ).forEach { path ->
            val response = adviser.send("DELETE", path)
            assertThat(response.status).`as`("$path: ${response.contentAsString}").isEqualTo(400)
            assertThat(response.contentAsString).contains("is still used elsewhere").doesNotContain(shared.code)
            assertThat(contents()).`as`(path).isEqualTo(before)
        }
        assertThat(portfolioRepository.findById(adviser.own.id)).isPresent
    }

    @Test
    fun `should delete an asset that only portfolios the caller may change use`() {
        val adviser = Holder()
        share(adviser, ShareAccessLevel.FULL)
        val asset = adviser.account("OPEN")
        val use = trn().copy(assetId = asset.id, trnType = TrnType.ADD)
        assertThat(adviser.send("POST", "/trns", TrnRequest(shared.id, listOf(use))).status).isEqualTo(200)

        assertThat(adviser.send("DELETE", "/assets/me/${asset.id}").status).isEqualTo(200)
        assertThat(trnRepository.existsByAssetId(asset.id)).isFalse()
    }
}