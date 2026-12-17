package com.beancounter.marketdata.assets.valuation

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets
import java.time.LocalDate

/**
 * Applies the committed institution and valuation migration to minimal H2 tables.
 * `@SpringMvcDbTest` contexts run with Flyway disabled, so this is the only test that
 * executes the file itself: it must re-run cleanly, backfill `valued_at` from the
 * latest price of a PRIVATE asset only, and give the institution table its constraints.
 */
class InstitutionValuationsMigrationTest {
    private val migrationFile = "V60__institution_valuations.sql"

    private fun migrated(): JdbcTemplate {
        val resource = ClassPathResource("db/migration/$migrationFile")
        assertThat(resource.exists())
            .withFailMessage("Migration file db/migration/%s not found on classpath", migrationFile)
            .isTrue()
        val dataSource =
            JdbcDataSource().apply {
                setUrl(
                    "jdbc:h2:mem:institution-valuations-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1;" +
                        "NON_KEYWORDS=SYSTEM_USER"
                )
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute("CREATE TABLE system_user (id VARCHAR(255) PRIMARY KEY)")
        jdbcTemplate.execute(
            "CREATE TABLE asset (id VARCHAR(255) PRIMARY KEY, code VARCHAR(255) NOT NULL, market_code VARCHAR(255))"
        )
        jdbcTemplate.execute(
            "CREATE TABLE market_data (id VARCHAR(255) PRIMARY KEY, asset_id VARCHAR(255), price_date DATE)"
        )
        jdbcTemplate.execute("CREATE TABLE user_preferences (id VARCHAR(255) PRIMARY KEY)")
        jdbcTemplate.update("INSERT INTO system_user (id) VALUES ('owner')")
        jdbcTemplate.update("INSERT INTO user_preferences (id) VALUES ('prefs')")
        jdbcTemplate.update(
            "INSERT INTO asset (id, code, market_code) VALUES " +
                "('priced', 'owner.SAVINGS', 'PRIVATE'), " +
                "('unpriced', 'owner.CURRENT', 'PRIVATE'), " +
                "('listed', 'AAPL', 'NASDAQ')"
        )
        jdbcTemplate.update(
            "INSERT INTO market_data (id, asset_id, price_date) VALUES " +
                "('p1', 'priced', '2026-01-31'), " +
                "('p2', 'priced', '2026-03-31'), " +
                "('p3', 'priced', '2026-02-28'), " +
                "('p4', 'listed', '2026-03-31')"
        )

        // Applied twice: a re-run (ddl-auto may have added the columns first) must be a no-op.
        repeat(2) { apply(jdbcTemplate) }
        return jdbcTemplate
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

    @Test
    fun `should backfill valued_at from the latest price of a private asset only`() {
        val jdbcTemplate = migrated()

        assertThat(valuedAt(jdbcTemplate, "priced")).isEqualTo(LocalDate.of(2026, 3, 31))
        assertThat(valuedAt(jdbcTemplate, "unpriced")).isNull()
        assertThat(valuedAt(jdbcTemplate, "listed")).isNull()
    }

    @Test
    fun `should leave a valued date alone when the migration runs again`() {
        val jdbcTemplate = migrated()
        jdbcTemplate.update("UPDATE asset SET valued_at = '2026-06-30' WHERE id = 'priced'")

        apply(jdbcTemplate)

        assertThat(valuedAt(jdbcTemplate, "priced")).isEqualTo(LocalDate.of(2026, 6, 30))
    }

    @Test
    fun `should add a nullable stale window to user preferences`() {
        val jdbcTemplate = migrated()

        val staleDays =
            jdbcTemplate.queryForObject(
                "SELECT valuation_stale_days FROM user_preferences WHERE id = 'prefs'",
                Int::class.javaObjectType
            )

        assertThat(staleDays).isNull()
    }

    @Test
    fun `should keep institution names unique per owner and unlink assets when one is deleted`() {
        val jdbcTemplate = migrated()
        jdbcTemplate.update("INSERT INTO institution (id, name, owner_id) VALUES ('bank', 'Bank', 'owner')")
        jdbcTemplate.update("UPDATE asset SET institution_id = 'bank' WHERE id = 'priced'")

        assertThatThrownBy {
            jdbcTemplate.update("INSERT INTO institution (id, name, owner_id) VALUES ('twin', 'Bank', 'owner')")
        }.isInstanceOf(DataIntegrityViolationException::class.java)

        jdbcTemplate.update("DELETE FROM institution WHERE id = 'bank'")
        val link =
            jdbcTemplate.queryForObject(
                "SELECT institution_id FROM asset WHERE id = 'priced'",
                String::class.java
            )
        assertThat(link).isNull()
    }

    @Test
    fun `should remove a user's institutions with the user`() {
        val jdbcTemplate = migrated()
        jdbcTemplate.update("INSERT INTO institution (id, name, owner_id) VALUES ('bank', 'Bank', 'owner')")

        jdbcTemplate.update("DELETE FROM system_user WHERE id = 'owner'")

        val remaining = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM institution", Int::class.java)
        assertThat(remaining).isZero()
    }
}