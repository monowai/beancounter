package com.beancounter.marketdata.payslip

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.nio.charset.StandardCharsets

/**
 * Applies the payslip salary migration to minimal H2 `trn` and `portfolio` tables, in the MySQL
 * mode the service tests run in and in PostgreSQL mode. A payslip's salary leg recorded as
 * INCOME becomes a DEPOSIT that credits the same cash, and the PROPOSED auto-settle pair of such
 * a leg is removed. Every case applies the file twice: the second run must change nothing.
 */
class PayslipSalaryDepositMigrationTest {
    private val statements: List<String> by lazy {
        val resource = ClassPathResource("db/migration/V63__payslip_salary_deposit.sql")
        assertThat(resource.exists()).isTrue()
        resource.inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readLines() }
            .filterNot { it.trim().startsWith("--") }
            .joinToString("\n")
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun database(mode: String): JdbcTemplate {
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:payslip-deposit-${System.nanoTime()};MODE=$mode;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute("CREATE TABLE portfolio (id VARCHAR(255) PRIMARY KEY, owner_id VARCHAR(255))")
        jdbcTemplate.execute(
            "CREATE TABLE trn (" +
                "id VARCHAR(255) PRIMARY KEY, provider VARCHAR(255), batch VARCHAR(255), " +
                "caller_id VARCHAR(255), trn_type VARCHAR(255), status VARCHAR(255), " +
                "quantity DECIMAL(15,6), price DECIMAL(15,6), trade_amount DECIMAL(38,2), " +
                "cash_amount DECIMAL(38,2), portfolio_id VARCHAR(255), asset_id VARCHAR(255), " +
                "cash_asset_id VARCHAR(255), trade_currency_code VARCHAR(255), " +
                "cash_currency_code VARCHAR(255), " +
                "CONSTRAINT uk_trn_caller UNIQUE (provider, batch, caller_id))"
        )
        listOf("payee" to "owner", "master" to "owner", "other" to "someone-else", "other-master" to "someone-else")
            .forEach { (id, owner) ->
                jdbcTemplate.update("INSERT INTO portfolio (id, owner_id) VALUES (?, ?)", id, owner)
            }
        return jdbcTemplate
    }

    /** One trn row. Defaults are a settled salary leg as it was recorded: INCOME on the bank account. */
    private data class Row(
        val id: String,
        val trnType: String = "INCOME",
        val provider: String = "PAYSLIP",
        val batch: String = "batch-$id",
        val callerId: String = "2026-03-25-1",
        val status: String = "SETTLED",
        val quantity: String = "10000",
        val price: String = "1",
        val tradeAmount: String = "10000",
        val cashAmount: String? = "10000",
        val portfolio: String = "payee",
        val asset: String = "bank",
        val cashAsset: String? = "bank",
        val tradeCurrency: String = "SGD",
        val cashCurrency: String? = "SGD"
    )

    private fun JdbcTemplate.insert(row: Row) =
        update(
            "INSERT INTO trn (id, provider, batch, caller_id, trn_type, status, quantity, price, trade_amount, " +
                "cash_amount, portfolio_id, asset_id, cash_asset_id, trade_currency_code, cash_currency_code) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            row.id,
            row.provider,
            row.batch,
            row.callerId,
            row.trnType,
            row.status,
            BigDecimal(row.quantity),
            BigDecimal(row.price),
            BigDecimal(row.tradeAmount),
            row.cashAmount?.let { BigDecimal(it) },
            row.portfolio,
            row.asset,
            row.cashAsset,
            row.tradeCurrency,
            row.cashCurrency
        )

    /** The auto-settle pair of a swept salary: out of the payee portfolio, into the master. */
    private fun JdbcTemplate.sweep(
        prefix: String,
        status: String,
        parentCallerId: String = "2026-03-25-1",
        from: String = "payee",
        to: String = "master"
    ) {
        insert(
            Row(
                "$prefix-out",
                "WITHDRAWAL",
                "BC-AUTO",
                parentCallerId,
                "$prefix-out",
                status,
                quantity = "-10000",
                cashAmount = "-10000",
                portfolio = from
            )
        )
        insert(Row("$prefix-in", "DEPOSIT", "BC-AUTO", parentCallerId, "$prefix-in", status, portfolio = to))
    }

    private fun JdbcTemplate.migrateTwice() = repeat(2) { statements.forEach { execute(it) } }

    /** Every column of every row, to prove a row is exactly as it was. */
    private fun JdbcTemplate.rows(): Map<String, Map<String, Any?>> =
        queryForList("SELECT * FROM trn").associate { it["ID"].toString() to it.minus("ID") }

    private fun JdbcTemplate.ids(): List<String> =
        queryForList("SELECT id FROM trn", String::class.java).filterNotNull()

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should turn a payslip salary leg into a deposit of the cash it credited`(mode: String) {
        val db = database(mode)
        db.insert(Row("salary"))
        // Recorded the way income is keyed by hand: one unit at the amount as its price.
        db.insert(Row("keyed", quantity = "1", price = "8000", tradeAmount = "8000", cashAmount = "8000"))
        val before = db.rows()

        db.migrateTwice()

        val after = db.rows()
        assertThat(after.getValue("salary")["TRN_TYPE"]).isEqualTo("DEPOSIT")
        assertThat(after.getValue("salary")["QUANTITY"] as BigDecimal).isEqualByComparingTo("10000")
        assertThat(after.getValue("keyed")["TRN_TYPE"]).isEqualTo("DEPOSIT")
        assertThat(after.getValue("keyed")["QUANTITY"] as BigDecimal).isEqualByComparingTo("8000")
        assertThat(after.getValue("keyed")["PRICE"] as BigDecimal).isEqualByComparingTo("1")
        val rewritten = setOf("TRN_TYPE", "QUANTITY", "PRICE")
        assertThat(after.mapValues { it.value - rewritten }).isEqualTo(before.mapValues { it.value - rewritten })
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave income that is not a payslip's and the other payslip legs exactly as they were`(mode: String) {
        val db = database(mode)
        db.insert(Row("interest", provider = "BC", callerId = "interest-1"))
        db.insert(Row("not-salary", callerId = "2026-03-25-2"))
        db.insert(
            Row(
                "tax",
                "DEDUCTION",
                callerId = "2026-03-25-3",
                quantity = "-500",
                tradeAmount = "500",
                cashAmount = "-500"
            )
        )
        db.insert(Row("cpf", "ADD", callerId = "2026-03-25-4", cashAmount = "0", asset = "cpf", cashAsset = null))
        val before = db.rows()

        db.migrateTwice()

        assertThat(db.rows()).isEqualTo(before)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave a salary leg it cannot convert without a rate as income`(mode: String) {
        val db = database(mode)
        db.insert(Row("other-currency", tradeCurrency = "USD", status = "PROPOSED"))
        db.insert(Row("other-account", cashAsset = "elsewhere"))
        db.insert(Row("no-account", cashAsset = null, cashCurrency = null))
        db.insert(Row("no-cash-amount", cashAmount = null))
        db.sweep("kept", "PROPOSED")
        val before = db.rows()

        db.migrateTwice()

        assertThat(db.rows()).isEqualTo(before)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should remove the proposed sweep of a converted salary and leave a settled one as it was`(mode: String) {
        val db = database(mode)
        db.insert(Row("waiting", status = "PROPOSED", callerId = "2026-04-25-1"))
        db.sweep("waiting-sweep", "PROPOSED", "2026-04-25-1")
        db.insert(Row("paid"))
        db.sweep("paid-sweep", "SETTLED")
        val settledSweep = db.rows().filterKeys { it.startsWith("paid-sweep") }

        db.migrateTwice()

        assertThat(db.ids()).containsExactlyInAnyOrder("waiting", "paid", "paid-sweep-out", "paid-sweep-in")
        assertThat(db.rows().filterKeys { it.startsWith("paid-sweep") }).isEqualTo(settledSweep)
        assertThat(db.rows().getValue("waiting")["STATUS"]).isEqualTo("PROPOSED")
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave proposed sweeps that are not this payslip's own`(mode: String) {
        val db = database(mode)
        db.insert(Row("waiting", status = "PROPOSED"))
        db.sweep("own", "PROPOSED")
        // A dividend's pair, another owner's pair under the same caller id, and one on another account.
        db.insert(Row("divi", "DIVI", "BC", callerId = "divi-1", status = "PROPOSED", asset = "equity"))
        db.sweep("divi-sweep", "PROPOSED", "divi-1")
        db.sweep("stranger", "PROPOSED", from = "other", to = "other-master")
        db.insert(
            Row("elsewhere", "DEPOSIT", "BC-AUTO", "2026-03-25-1", "elsewhere", "PROPOSED", asset = "another-bank")
        )

        db.migrateTwice()

        assertThat(db.ids()).containsExactlyInAnyOrder(
            "waiting",
            "divi",
            "divi-sweep-out",
            "divi-sweep-in",
            "stranger-out",
            "stranger-in",
            "elsewhere"
        )
    }
}