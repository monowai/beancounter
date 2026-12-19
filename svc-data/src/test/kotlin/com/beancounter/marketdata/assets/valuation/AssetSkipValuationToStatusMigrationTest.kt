package com.beancounter.marketdata.assets.valuation

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the committed migrations that added `asset.skip_valuation` and then folded it
 * into `asset.status` to a minimal H2 `asset` table. `@SpringMvcDbTest` contexts run with
 * Flyway disabled, so this is the only test that executes the files themselves: an asset
 * taken out of valuation becomes inactive, nothing else moves, the column goes, and the
 * migration re-runs cleanly.
 */
class AssetSkipValuationToStatusMigrationTest {
    private val addColumn = "V61__asset_skip_valuation.sql"
    private val toStatus = "V64__asset_skip_valuation_to_status.sql"

    private fun database(): JdbcTemplate {
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:asset-skip-to-status-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute(
            "CREATE TABLE asset (id VARCHAR(40) PRIMARY KEY, code VARCHAR(255) NOT NULL, status VARCHAR(255))"
        )
        return jdbcTemplate
    }

    private fun migrate(
        jdbcTemplate: JdbcTemplate,
        migrationFile: String
    ) {
        val resource = ClassPathResource("db/migration/$migrationFile")
        assertThat(resource.exists())
            .withFailMessage("Migration file db/migration/%s not found on classpath", migrationFile)
            .isTrue()
        resource.inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { jdbcTemplate.execute(it) }
    }

    private fun asset(
        jdbcTemplate: JdbcTemplate,
        id: String,
        status: String
    ) {
        jdbcTemplate.update("INSERT INTO asset (id, code, status) VALUES (?, ?, ?)", id, id, status)
    }

    private fun status(
        jdbcTemplate: JdbcTemplate,
        id: String
    ): String? = jdbcTemplate.queryForObject("SELECT status FROM asset WHERE id = ?", String::class.java, id)

    private fun hasSkipColumn(jdbcTemplate: JdbcTemplate): Boolean =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM information_schema.columns " +
                "WHERE UPPER(table_name) = 'ASSET' AND UPPER(column_name) = 'SKIP_VALUATION'",
            Int::class.java
        ) != 0

    @Test
    fun `should make a skipped asset inactive, leave the others and drop the column`() {
        val jdbcTemplate = database()
        asset(jdbcTemplate, "skipped", "Active")
        asset(jdbcTemplate, "listed", "Active")
        asset(jdbcTemplate, "closed", "Inactive")
        migrate(jdbcTemplate, addColumn)
        jdbcTemplate.update("UPDATE asset SET skip_valuation = TRUE WHERE id = 'skipped'")

        migrate(jdbcTemplate, toStatus)

        assertThat(status(jdbcTemplate, "skipped")).isEqualTo("Inactive")
        assertThat(status(jdbcTemplate, "listed")).isEqualTo("Active")
        assertThat(status(jdbcTemplate, "closed")).isEqualTo("Inactive")
        assertThat(hasSkipColumn(jdbcTemplate)).isFalse()
    }

    @Test
    fun `should change nothing when run again after the column has gone`() {
        val jdbcTemplate = database()
        asset(jdbcTemplate, "skipped", "Active")
        asset(jdbcTemplate, "listed", "Active")
        migrate(jdbcTemplate, addColumn)
        jdbcTemplate.update("UPDATE asset SET skip_valuation = TRUE WHERE id = 'skipped'")
        migrate(jdbcTemplate, toStatus)
        jdbcTemplate.update("UPDATE asset SET status = 'Active' WHERE id = 'skipped'")

        migrate(jdbcTemplate, toStatus)

        assertThat(status(jdbcTemplate, "skipped")).isEqualTo("Active")
        assertThat(status(jdbcTemplate, "listed")).isEqualTo("Active")
        assertThat(hasSkipColumn(jdbcTemplate)).isFalse()
    }
}