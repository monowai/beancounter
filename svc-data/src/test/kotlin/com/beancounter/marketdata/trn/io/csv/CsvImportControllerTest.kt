package com.beancounter.marketdata.trn.io.csv

import com.beancounter.auth.MockAuthConfig
import com.beancounter.client.ingest.FxTransactions
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.BrokerInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.Constants.Companion.aaplInput
import com.beancounter.marketdata.Constants.Companion.msftInput
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.enrichment.DefaultEnricher
import com.beancounter.marketdata.assets.enrichment.EnrichmentFactory
import com.beancounter.marketdata.assets.figi.FigiProxy
import com.beancounter.marketdata.portfolio.PortfolioRepository
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.trn.TrnRepository
import com.beancounter.marketdata.utils.BcMvcHelper
import com.beancounter.marketdata.utils.RegistrationUtils
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.startsWith
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal

private const val CSV_IMPORT = "/trns/import/csv"

/**
 * `POST /trns/import/csv`: a user's CSV, in any layout, previewed and recorded by svc-data
 * through the same row import the CSV queue uses.
 */
@SpringMvcDbTest
internal class CsvImportControllerTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @MockitoBean
    private lateinit var figiProxy: FigiProxy

    @MockitoBean
    private lateinit var fxTransactions: FxTransactions

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var portfolioRepository: PortfolioRepository

    @Autowired
    private lateinit var portfolioShareRepository: PortfolioShareRepository

    @Autowired
    private lateinit var enrichmentFactory: EnrichmentFactory

    @Autowired
    private lateinit var defaultEnricher: DefaultEnricher

    private lateinit var token: Jwt
    private lateinit var helper: BcMvcHelper

    private val headers = listOf("Trade Date", "Action", "Symbol", "Shares", "Price", "Amount", "Ref")

    private val mapping =
        CsvMapping(
            columns = listOf("Date", "Type", "Code", "Quantity", "Price", "TradeAmount", null),
            typeValues = mapOf("Bought" to TrnType.BUY, "Sold" to TrnType.SELL, "Dividend" to TrnType.DIVI),
            dateFormat = CsvDateFormat.DAY_FIRST,
            market = "NASDAQ"
        )

    private val bcHeaders =
        listOf(
            "Batch",
            "CallerId",
            "Type",
            "Market",
            "Code",
            "Name",
            "CashAccount",
            "CashCurrency",
            "Date",
            "Quantity",
            "BaseRate",
            "TradeCurrency",
            "Price",
            "Fees",
            "PortfolioRate",
            "TradeAmount",
            "CashAmount",
            "Comments"
        )

    /** One BUY in Beancounter's own format, settling into [cashAccount] when it names one. */
    private fun bcRow(
        cashAccount: String = "",
        callerId: String = "C-1"
    ) = listOf(
        "B-1",
        callerId,
        "BUY",
        "NASDAQ",
        "MSFT",
        "",
        cashAccount,
        "USD",
        "2024-02-13",
        "5",
        "",
        "USD",
        "100",
        "0",
        "",
        "",
        "",
        ""
    )

    private fun account(
        owner: Jwt,
        code: String
    ) = BcMvcHelper(mockMvc, owner).asset(
        AssetRequest(AssetInput.toAccount(USD, code, "$code account", owner = ""))
    )

    /**
     * A caller reference is unique per owner, not per portfolio, so each test that records
     * uses its own [month].
     */
    private fun rows(month: Int = 2): List<List<String>> {
        val mm = month.toString().padStart(2, '0')
        return listOf(
            listOf("13/$mm/2024", "Bought", "MSFT", "10", "100", "", "r1"),
            listOf("14/$mm/2024", "Sold", "MSFT", "4", "110", "", "r2"),
            listOf("15/$mm/2024", "Dividend", "MSFT", "6", "", "12.5", "r3")
        )
    }

    private fun user(name: String): Jwt =
        RegistrationUtils.registerUser(
            mockMvc,
            mockAuthConfig.getUserToken(SystemUser(id = "csv-$name", email = "csv-$name@test.com"))
        )

    @BeforeEach
    fun configure() {
        enrichmentFactory.register(defaultEnricher)
        token = user("owner")
        helper = BcMvcHelper(mockMvc, token)
        helper.asset(AssetRequest(msftInput))
        helper.asset(AssetRequest(aaplInput))
    }

    private fun portfolio(code: String): Portfolio =
        helper.portfolio(PortfolioInput(code = code, name = code, currency = USD.code))

    private fun request(
        portfolio: Portfolio,
        record: Boolean = false,
        csvRows: List<List<String>> = rows(),
        csvMapping: CsvMapping? = mapping,
        csvHeaders: List<String> = headers,
        dateFormatConfirmed: Boolean = false,
        brokerId: String? = null
    ) = CsvImportRequest(
        portfolioId = portfolio.id,
        brokerId = brokerId,
        headers = csvHeaders,
        rows = csvRows,
        mapping = csvMapping,
        dateFormatConfirmed = dateFormatConfirmed,
        record = record
    )

    private fun post(
        request: CsvImportRequest,
        caller: Jwt = token
    ): ResultActions =
        mockMvc.perform(
            post(CSV_IMPORT)
                .with(jwt().jwt(caller))
                .content(objectMapper.writeValueAsBytes(request))
                .contentType(MediaType.APPLICATION_JSON)
        )

    private fun trnsOf(portfolio: Portfolio): List<Trn> =
        trnRepository.findAll().filter { it.portfolio.id == portfolio.id }.sortedBy { it.tradeDate }

    @Test
    fun `should preview the mapped rows and write nothing`() {
        val portfolio = portfolio("CSV-DRY")

        post(request(portfolio))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.rows.length()").value(3))
            .andExpect(jsonPath("$.data.rows[0].index").value(0))
            .andExpect(jsonPath("$.data.rows[0].row.length()").value(22))
            .andExpect(jsonPath("$.data.rows[0].row[2]").value("BUY"))
            .andExpect(jsonPath("$.data.rows[0].row[3]").value("NASDAQ"))
            .andExpect(jsonPath("$.data.rows[0].row[8]").value("2024-02-13"))
            .andExpect(jsonPath("$.data.rows[0].problems").isEmpty)
            .andExpect(jsonPath("$.data.dateFormat.format").value("DD/MM/YYYY"))
            .andExpect(jsonPath("$.data.dateFormat.status").value("PROVEN"))
            .andExpect(jsonPath("$.data.missing").isEmpty)
            .andExpect(jsonPath("$.data.recorded").value(0))

        assertThat(trnsOf(portfolio)).isEmpty()
    }

    @Test
    fun `should record every mapped row through the trn import`() {
        val portfolio = portfolio("CSV-REC")

        post(request(portfolio, record = true, csvRows = rows(month = 3)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.recorded").value(3))

        val trns = trnsOf(portfolio)
        assertThat(trns).extracting<TrnType> { it.trnType }.containsExactly(TrnType.BUY, TrnType.SELL, TrnType.DIVI)
        assertThat(trns).allSatisfy { assertThat(it.asset.code).isEqualTo("MSFT") }
        assertThat(trns[0].quantity).isEqualByComparingTo(BigDecimal("10"))
        assertThat(trns[0].price).isEqualByComparingTo(BigDecimal("100"))
        assertThat(trns[1].quantity).isEqualByComparingTo(BigDecimal("4"))
        assertThat(trns[1].price).isEqualByComparingTo(BigDecimal("110"))
        assertThat(trns[2].tradeAmount).isEqualByComparingTo(BigDecimal("12.5"))
        assertThat(trns.map { it.callerRef?.batch }).containsExactly("20240313", "20240314", "20240315")
        assertThat(trns.map { it.callerRef?.callerId }).allSatisfy { assertThat(it).startsWith("MSFT-") }
    }

    @Test
    fun `should not add the rows again when the same file is recorded twice`() {
        val portfolio = portfolio("CSV-TWICE")

        post(request(portfolio, record = true, csvRows = rows(month = 4))).andExpect(status().isOk)
        post(request(portfolio, record = true, csvRows = rows(month = 4)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.recorded").value(3))

        assertThat(trnsOf(portfolio)).hasSize(3)
    }

    @Test
    fun `should import a row and import it again when its cash is in a portfolio the caller cannot see`() {
        val funding = helper.portfolio(PortfolioInput(code = "CSV-FUNDER", name = "Funding", currency = USD.code))
        val portfolio = portfolioRepository.save(portfolio("CSV-FUNDED").copy(cashPortfolioId = funding.id))
        val adviser = user("adviser")
        portfolioShareRepository.save(
            PortfolioShare(
                portfolio = portfolio,
                sharedWith = BcMvcHelper(mockMvc, adviser).portfolio(PortfolioInput(code = "CSV-ADVISER")).owner,
                createdBy = portfolio.owner,
                accessLevel = ShareAccessLevel.FULL,
                status = ShareStatus.ACTIVE
            )
        )

        fun import(cashAmount: String) {
            val bought = bcRow(callerId = "FUNDED-1").toMutableList()
            bought[bcHeaders.indexOf("CashAmount")] = cashAmount
            val rows = request(portfolio, true, listOf(bought), null, bcHeaders)
            val answer =
                post(rows, adviser)
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            assertThat(answer).doesNotContain(funding.code).doesNotContain(trnsOf(funding).map { it.id })
        }

        import("-500")
        assertThat(trnsOf(funding).single().tradeAmount).isEqualByComparingTo("500")
        import("-400")
        assertThat(trnsOf(funding).single().tradeAmount).isEqualByComparingTo("400")
    }

    @Test
    fun `should record the rows it can and report the ones it cannot`() {
        val portfolio = portfolio("CSV-SKIP")
        val withBad = rows(month = 5) + listOf(listOf("16/05/2024", "Gifted", "MSFT", "1", "1", "", "r4"))

        post(request(portfolio, record = true, csvRows = withBad))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.rows[3].row").doesNotExist())
            .andExpect(jsonPath("$.data.rows[3].problems[0]").value("No type for \"Gifted\""))
            .andExpect(jsonPath("$.data.recorded").value(3))

        assertThat(trnsOf(portfolio)).hasSize(3)
    }

    @Test
    fun `should record nothing when the trn import refuses one row`() {
        val portfolio = portfolio("CSV-ALL")
        val withMarket =
            mapping.copy(
                columns = listOf("Date", "Type", "Code", "Quantity", "Price", "TradeAmount", "Market")
            )
        val csvRows =
            listOf(
                listOf("13/02/2024", "Bought", "AAPL", "10", "100", "", "NASDAQ"),
                listOf("14/02/2024", "Bought", "MSFT", "1", "100", "", "NOSUCHMARKET")
            )

        post(request(portfolio, record = true, csvRows = csvRows, csvMapping = withMarket))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value(startsWith("Row 2:")))

        assertThat(trnsOf(portfolio)).isEmpty()
    }

    @Test
    fun `should not find another user's portfolio`() {
        val portfolio = portfolio("CSV-OTHER")
        val intruder = user("intruder")

        post(request(portfolio, record = true), intruder).andExpect(status().isNotFound)
        post(request(portfolio), intruder).andExpect(status().isNotFound)

        assertThat(trnsOf(portfolio)).isEmpty()
    }

    @Test
    fun `should not record into another user's broker`() {
        val portfolio = portfolio("CSV-BROKER")
        val intruder = user("broker-owner")
        val created =
            mockMvc
                .perform(
                    post("/brokers")
                        .with(jwt().jwt(intruder))
                        .content(objectMapper.writeValueAsBytes(BrokerInput(name = "CSV-THEIRS")))
                        .contentType(MediaType.APPLICATION_JSON)
                ).andExpect(status().isCreated)
                .andReturn()
        val theirBroker =
            objectMapper
                .readTree(created.response.contentAsByteArray)
                .path("data")
                .path("id")
                .asString()

        post(request(portfolio, record = true, brokerId = theirBroker)).andExpect(status().isNotFound)

        assertThat(trnsOf(portfolio)).isEmpty()
    }

    @Test
    fun `should refuse to record dates that contradict each other`() {
        val portfolio = portfolio("CSV-CONFLICT")
        val csvRows =
            listOf(
                listOf("20/02/2024", "Bought", "MSFT", "1", "100", "", ""),
                listOf("2/20/2024", "Bought", "MSFT", "1", "100", "", "")
            )

        post(request(portfolio, csvRows = csvRows))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.dateFormat.status").value("CONFLICT"))
        post(request(portfolio, record = true, csvRows = csvRows, dateFormatConfirmed = true))
            .andExpect(status().isBadRequest)

        assertThat(trnsOf(portfolio)).isEmpty()
    }

    @Test
    fun `should record dates that fit two formats only once the format is confirmed`() {
        val portfolio = portfolio("CSV-AMBIG")
        val csvRows = listOf(listOf("03/02/2024", "Bought", "MSFT", "1", "100", "", ""))
        val monthFirst = mapping.copy(dateFormat = CsvDateFormat.MONTH_FIRST)

        post(request(portfolio, record = true, csvRows = csvRows, csvMapping = monthFirst))
            .andExpect(status().isBadRequest)
        assertThat(trnsOf(portfolio)).isEmpty()

        post(request(portfolio, record = true, csvRows = csvRows, csvMapping = monthFirst, dateFormatConfirmed = true))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.dateFormat.status").value("AMBIGUOUS"))
            .andExpect(jsonPath("$.data.rows[0].row[8]").value("2024-03-02"))
        assertThat(trnsOf(portfolio)).hasSize(1)
    }

    @Test
    fun `should read dates in the format the file proves unless the user confirmed another`() {
        val portfolio = portfolio("CSV-PROVEN")
        val wrongGuess = mapping.copy(dateFormat = CsvDateFormat.MONTH_FIRST)

        post(request(portfolio, csvMapping = wrongGuess))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.rows[0].row[8]").value("2024-02-13"))
    }

    @Test
    fun `should refuse to record while a required column is unmapped`() {
        val portfolio = portfolio("CSV-MISSING")
        val noQuantity = mapping.copy(columns = listOf("Date", "Type", "Code", null, "Price", "TradeAmount", null))

        post(request(portfolio, csvMapping = noQuantity))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.missing[0]").value("Quantity"))
        post(request(portfolio, record = true, csvMapping = noQuantity)).andExpect(status().isBadRequest)

        assertThat(trnsOf(portfolio)).isEmpty()
    }

    @Test
    fun `should refuse a foreign layout sent with no mapping`() {
        post(request(portfolio("CSV-NOMAP"), csvMapping = null)).andExpect(status().isBadRequest)
    }

    @Test
    fun `should refuse a mapping that names a column Beancounter does not map`() {
        val bogus = mapping.copy(columns = listOf("Date", "Type", "Code", "Quantity", "Price", "Broker", null))

        post(request(portfolio("CSV-BOGUS"), csvMapping = bogus)).andExpect(status().isBadRequest)
    }

    @Test
    fun `should record a file in Beancounter's own format as it is`() {
        val portfolio = portfolio("CSV-BC")

        post(request(portfolio, record = true, csvHeaders = bcHeaders, csvRows = listOf(bcRow()), csvMapping = null))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.recorded").value(1))
            .andExpect(jsonPath("$.data.dateFormat.status").value("NONE"))

        val trn = trnsOf(portfolio).single()
        assertThat(trn.callerRef?.batch).isEqualTo("B-1")
        assertThat(trn.callerRef?.callerId).isEqualTo("C-1")
        assertThat(trn.quantity).isEqualByComparingTo(BigDecimal("5"))
    }

    @Test
    fun `should report a Beancounter-format row that stops before Comments and record the rest`() {
        val portfolio = portfolio("CSV-SHORT")
        val csvRows = listOf(bcRow().take(10), bcRow(callerId = "C-2"))

        post(request(portfolio, record = true, csvHeaders = bcHeaders, csvRows = csvRows, csvMapping = null))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.recorded").value(1))
            .andExpect(jsonPath("$.data.rows[0].row").doesNotExist())
            .andExpect(
                jsonPath("$.data.rows[0].problems[0]").value("The row has 10 cells; Beancounter's format needs 18")
            )

        assertThat(trnsOf(portfolio).single().callerRef?.callerId).isEqualTo("C-2")
    }

    @Test
    fun `should skip blank and comment lines`() {
        val portfolio = portfolio("CSV-BLANK")
        val csvRows = listOf(listOf("# exported", "", "", "", "", "", ""), listOf(" ", "", "", "", "", "", "")) + rows()

        post(request(portfolio, csvRows = csvRows))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.rows.length()").value(3))
            .andExpect(jsonPath("$.data.rows[0].index").value(2))
    }

    @Test
    fun `should refuse more rows than one import takes`() {
        val tooMany = List(CsvImportService.MAX_ROWS + 1) { rows()[0] }

        post(request(portfolio("CSV-MANY"), csvRows = tooMany)).andExpect(status().isBadRequest)
    }

    @Test
    fun `should not settle into another user's account named by its id`() {
        val portfolio = portfolio("CSV-THEIR-CASH")
        val theirs = account(user("cash-owner"), "THEIR-USD")
        val row = bcRow(cashAccount = theirs.id, callerId = "C-THEIRS")

        post(request(portfolio, record = true, csvHeaders = bcHeaders, csvRows = listOf(row), csvMapping = null))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value(startsWith("Row 1:")))

        assertThat(trnsOf(portfolio)).isEmpty()
        assertThat(trnRepository.findAll().filter { it.cashAsset?.id == theirs.id }).isEmpty()
    }

    @Test
    fun `should settle into the owner's own account named by its id`() {
        val portfolio = portfolio("CSV-MY-CASH")
        val mine = account(token, "MY-USD")
        val row = bcRow(cashAccount = mine.id, callerId = "C-MINE")

        post(request(portfolio, record = true, csvHeaders = bcHeaders, csvRows = listOf(row), csvMapping = null))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.recorded").value(1))

        assertThat(trnsOf(portfolio).single().cashAsset?.id).isEqualTo(mine.id)
    }
}