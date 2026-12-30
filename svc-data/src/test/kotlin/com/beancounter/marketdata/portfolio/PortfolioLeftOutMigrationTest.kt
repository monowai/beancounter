package com.beancounter.marketdata.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/** Applies V75 to a minimal H2 `portfolio` table: Spring contexts run with Flyway disabled. */
class PortfolioLeftOutMigrationTest {
    private val jdbc =
        JdbcTemplate(
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:left-out-${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        )

    private fun migrate() =
        ClassPathResource("db/migration/V75__portfolio_left_out.sql")
            .inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }
            .let(jdbc::execute)

    private fun stored() = jdbc.queryForObject("SELECT left_out FROM portfolio WHERE id = 'p1'", String::class.java)

    @Test
    fun `should leave out nothing for a valuation stored before, and keep what one stored since does`() {
        jdbc.execute("CREATE TABLE portfolio (id VARCHAR(255) PRIMARY KEY, gain_on_day NUMERIC(15, 4))")
        jdbc.update("INSERT INTO portfolio (id, gain_on_day) VALUES ('p1', 12.5)")

        migrate()
        assertThat(stored()).isNull()

        jdbc.update("UPDATE portfolio SET left_out = '[]' WHERE id = 'p1'")
        migrate()
        assertThat(stored()).isEqualTo("[]")
    }
}