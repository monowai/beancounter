package com.beancounter.marketdata.assets.valuation

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the committed `asset.skip_valuation` migration to a minimal H2 `asset` table.
 * `@SpringMvcDbTest` contexts run with Flyway disabled, so this is the only test that
 * executes the file itself: it must re-run cleanly and leave existing assets listed.
 */
class AssetSkipValuationMigrationTest {
    private val migrationFile = "V61__asset_skip_valuation.sql"

    @Test
    fun `should add skip_valuation defaulting existing assets to false and keep a set value on re-run`() {
        val resource = ClassPathResource("db/migration/$migrationFile")
        assertThat(resource.exists())
            .withFailMessage("Migration file db/migration/%s not found on classpath", migrationFile)
            .isTrue()
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:asset-skip-valuation-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute("CREATE TABLE asset (id VARCHAR(40) PRIMARY KEY, code VARCHAR(255) NOT NULL)")
        jdbcTemplate.update("INSERT INTO asset (id, code) VALUES ('existing', 'SAVINGS')")
        val statements =
            resource.inputStream
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
                .split(";")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

        statements.forEach { jdbcTemplate.execute(it) }
        assertThat(skipped(jdbcTemplate)).isFalse()

        jdbcTemplate.update("UPDATE asset SET skip_valuation = TRUE WHERE id = 'existing'")
        statements.forEach { jdbcTemplate.execute(it) }
        assertThat(skipped(jdbcTemplate)).isTrue()
    }

    private fun skipped(jdbcTemplate: JdbcTemplate): Boolean? =
        jdbcTemplate.queryForObject(
            "SELECT skip_valuation FROM asset WHERE id = 'existing'",
            Boolean::class.java
        )
}