package com.beancounter.marketdata.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies V69 to minimal H2 `broker` and `portfolio` tables. `@SpringMvcDbTest` contexts run with
 * Flyway disabled, so this is the test that executes the migration file itself.
 */
class PortfolioDefaultBrokerMigrationTest {
    private fun migrated(): JdbcTemplate {
        val sql =
            ClassPathResource("db/migration/V69__portfolio_default_broker.sql")
                .inputStream
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:default-broker-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute("CREATE TABLE broker (id VARCHAR(255) PRIMARY KEY)")
        jdbcTemplate.execute("CREATE TABLE portfolio (id VARCHAR(255) PRIMARY KEY)")
        // Applied twice: a re-run must not fail.
        repeat(2) { jdbcTemplate.execute(sql) }
        return jdbcTemplate
    }

    @Test
    fun `should clear a portfolio's default broker when the broker is deleted`() {
        val jdbc = migrated()
        jdbc.update("INSERT INTO broker (id) VALUES ('b1')")
        jdbc.update("INSERT INTO portfolio (id, default_broker_id) VALUES ('p1', 'b1')")

        jdbc.update("DELETE FROM broker WHERE id = 'b1'")

        assertThat(
            jdbc.queryForObject("SELECT default_broker_id FROM portfolio WHERE id = 'p1'", String::class.java)
        ).isNull()
    }
}