package com.beancounter.marketdata.trn

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate

/**
 * Applies V71 to minimal H2 `portfolio` and `trn` tables. `@SpringMvcDbTest` contexts run with
 * Flyway disabled, so this is the test that executes the migration file itself.
 */
class TrnCashPortfolioMigrationTest {
    private fun migrated(): JdbcTemplate {
        val sql = ClassPathResource("db/migration/V71__trn_cash_portfolio.sql").getContentAsString(Charsets.UTF_8)
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:trn-cash-portfolio-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbc = JdbcTemplate(dataSource)
        jdbc.execute("CREATE TABLE portfolio (id VARCHAR(255) PRIMARY KEY)")
        jdbc.execute("CREATE TABLE trn (id VARCHAR(255) PRIMARY KEY)")
        jdbc.update("INSERT INTO trn (id) VALUES ('before')")
        // Applied twice: a re-run must not fail.
        repeat(2) { jdbc.execute(sql) }
        return jdbc
    }

    private fun JdbcTemplate.payerOf(trnId: String): String? =
        queryForObject("SELECT cash_portfolio_id FROM trn WHERE id = ?", String::class.java, trnId)

    @Test
    fun `should keep a trade and clear the portfolio that paid when that portfolio is deleted`() {
        val jdbc = migrated()
        jdbc.update("INSERT INTO portfolio (id) VALUES ('bank')")
        jdbc.update("INSERT INTO trn (id, cash_portfolio_id) VALUES ('t1', 'bank')")
        assertThat(jdbc.payerOf("t1")).isEqualTo("bank")

        jdbc.update("DELETE FROM portfolio WHERE id = 'bank'")

        assertThat(jdbc.payerOf("t1")).isNull()
        assertThat(jdbc.payerOf("before")).isNull()
    }
}