package com.beancounter.marketdata.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.nio.charset.StandardCharsets

/** Applies V74 to a minimal H2 `portfolio` table: Spring contexts run with Flyway disabled. */
class PortfolioGainOnDayValueMigrationTest {
    private val jdbc =
        JdbcTemplate(
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:gain-on-day-value-${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        )

    private fun migrate() =
        ClassPathResource("db/migration/V74__portfolio_gain_on_day_value.sql")
            .inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }
            .let(jdbc::execute)

    private fun stored() =
        jdbc.queryForObject("SELECT gain_on_day_value FROM portfolio WHERE id = 'p1'", BigDecimal::class.java)

    @Test
    fun `should not know the value of a change stored before, and keep one stored since`() {
        jdbc.execute("CREATE TABLE portfolio (id VARCHAR(255) PRIMARY KEY, gain_on_day NUMERIC(15, 4))")
        jdbc.update("INSERT INTO portfolio (id, gain_on_day) VALUES ('p1', 12.5)")

        migrate()
        assertThat(stored()).isNull()

        jdbc.update("UPDATE portfolio SET gain_on_day_value = 1000.1234 WHERE id = 'p1'")
        migrate()
        assertThat(stored()).isEqualByComparingTo("1000.1234")
    }
}