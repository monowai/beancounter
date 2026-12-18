package com.beancounter.marketdata.assets.valuation

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets
import java.time.LocalDate

/**
 * Applies the committed bank account `valued_at` backfill to minimal H2 tables.
 * `@SpringMvcDbTest` contexts run with Flyway disabled, so this is the only test that
 * executes the file itself: a PRIVATE bank account with no valued date takes the date of
 * its latest settled transaction, never a date after today, and nothing else moves.
 */
class AccountValuedAtFromTrnsMigrationTest {
    private val migrationFile = "V62__account_valued_at_from_trns.sql"
    private val early = LocalDate.of(2020, 1, 15)
    private val middle = LocalDate.of(2020, 2, 20)
    private val late = LocalDate.of(2020, 3, 25)

    private fun seeded(): JdbcTemplate {
        assertThat(ClassPathResource("db/migration/$migrationFile").exists())
            .withFailMessage("Migration file db/migration/%s not found on classpath", migrationFile)
            .isTrue()
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:account-valued-at-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute(
            "CREATE TABLE asset (id VARCHAR(255) PRIMARY KEY, code VARCHAR(255) NOT NULL, " +
                "market_code VARCHAR(255), category VARCHAR(255), valued_at DATE)"
        )
        jdbcTemplate.execute(
            "CREATE TABLE trn (id VARCHAR(255) PRIMARY KEY, asset_id VARCHAR(255) NOT NULL, " +
                "cash_asset_id VARCHAR(255), trade_date DATE, status VARCHAR(255))"
        )
        return jdbcTemplate
    }

    private fun asset(
        jdbcTemplate: JdbcTemplate,
        id: String,
        category: String = "ACCOUNT",
        marketCode: String = "PRIVATE",
        valuedAt: LocalDate? = null
    ) {
        jdbcTemplate.update(
            "INSERT INTO asset (id, code, market_code, category, valued_at) VALUES (?, ?, ?, ?, ?)",
            id,
            "owner.$id",
            marketCode,
            category,
            valuedAt
        )
    }

    private fun trn(
        jdbcTemplate: JdbcTemplate,
        assetId: String,
        tradeDate: LocalDate,
        cashAssetId: String? = null,
        status: String = "SETTLED"
    ) {
        jdbcTemplate.update(
            "INSERT INTO trn (id, asset_id, cash_asset_id, trade_date, status) VALUES (?, ?, ?, ?, ?)",
            "trn-${System.nanoTime()}",
            assetId,
            cashAssetId,
            tradeDate,
            status
        )
    }

    // Applied twice: a re-run must be a no-op.
    private fun migrate(jdbcTemplate: JdbcTemplate) {
        repeat(2) { apply(jdbcTemplate) }
    }

    private fun apply(jdbcTemplate: JdbcTemplate) {
        ClassPathResource("db/migration/$migrationFile")
            .inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { jdbcTemplate.execute(it) }
    }

    private fun valuedAt(
        jdbcTemplate: JdbcTemplate,
        assetId: String
    ): LocalDate? =
        jdbcTemplate.queryForObject(
            "SELECT valued_at FROM asset WHERE id = ?",
            LocalDate::class.java,
            assetId
        )

    private fun today(jdbcTemplate: JdbcTemplate): LocalDate? =
        jdbcTemplate.queryForObject("SELECT CURRENT_DATE", LocalDate::class.java)

    @Test
    fun `should take the latest trade date when the account is the transaction asset`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "account")
        trn(jdbcTemplate, "account", early)
        trn(jdbcTemplate, "account", late)
        trn(jdbcTemplate, "account", middle)

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isEqualTo(late)
    }

    @Test
    fun `should take the trade date when the account is only the cash asset of another transaction`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "account")
        asset(jdbcTemplate, "equity", category = "EQUITY", marketCode = "NASDAQ")
        trn(jdbcTemplate, "equity", middle, cashAssetId = "account")

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isEqualTo(middle)
    }

    @Test
    fun `should take the later date when the account is both an asset and a cash asset`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "cashLater")
        asset(jdbcTemplate, "assetLater")
        asset(jdbcTemplate, "equity", category = "EQUITY", marketCode = "NASDAQ")
        trn(jdbcTemplate, "cashLater", early)
        trn(jdbcTemplate, "equity", late, cashAssetId = "cashLater")
        trn(jdbcTemplate, "assetLater", late)
        trn(jdbcTemplate, "equity", early, cashAssetId = "assetLater")

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "cashLater")).isEqualTo(late)
        assertThat(valuedAt(jdbcTemplate, "assetLater")).isEqualTo(late)
    }

    @Test
    fun `should match the account category whatever its case`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "account", category = "Account")
        trn(jdbcTemplate, "account", middle)

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isEqualTo(middle)
    }

    @Test
    fun `should ignore proposed transactions`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "proposedOnly")
        asset(jdbcTemplate, "mixed")
        asset(jdbcTemplate, "equity", category = "EQUITY", marketCode = "NASDAQ")
        trn(jdbcTemplate, "proposedOnly", middle, status = "PROPOSED")
        trn(jdbcTemplate, "equity", late, cashAssetId = "proposedOnly", status = "PROPOSED")
        trn(jdbcTemplate, "mixed", early)
        trn(jdbcTemplate, "mixed", late, status = "PROPOSED")

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "proposedOnly")).isNull()
        assertThat(valuedAt(jdbcTemplate, "mixed")).isEqualTo(early)
    }

    @Test
    fun `should leave an account with no transactions unvalued`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "account")
        asset(jdbcTemplate, "other")
        trn(jdbcTemplate, "other", middle)

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isNull()
    }

    @Test
    fun `should clamp a future dated transaction to today`() {
        val jdbcTemplate = seeded()
        val today = today(jdbcTemplate)
        asset(jdbcTemplate, "account")
        trn(jdbcTemplate, "account", early)
        trn(jdbcTemplate, "account", LocalDate.now().plusYears(1))

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isEqualTo(today)
    }

    @Test
    fun `should leave an account that already has a valued date unchanged`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "account", valuedAt = early)
        trn(jdbcTemplate, "account", late)

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isEqualTo(early)
    }

    @Test
    fun `should leave a mutual fund and a non private asset untouched`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "fund", category = "MUTUAL FUND")
        asset(jdbcTemplate, "listed", marketCode = "NASDAQ")
        trn(jdbcTemplate, "fund", middle)
        trn(jdbcTemplate, "listed", middle)

        migrate(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "fund")).isNull()
        assertThat(valuedAt(jdbcTemplate, "listed")).isNull()
    }

    @Test
    fun `should change nothing when run again after a later transaction arrives`() {
        val jdbcTemplate = seeded()
        asset(jdbcTemplate, "account")
        trn(jdbcTemplate, "account", early)
        migrate(jdbcTemplate)
        trn(jdbcTemplate, "account", late)

        apply(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "account")).isEqualTo(early)
    }
}