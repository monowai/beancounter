package com.beancounter.position.performance.cache

import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.math.BigDecimal

/** Runs the committed migrations, which test contexts skip because their schema comes from the entity. */
class PerformanceSnapshotMigrationTest {
    private val dataSource =
        DriverManagerDataSource("jdbc:h2:mem:snapshots-${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
    private val jdbc = JdbcTemplate(dataSource)

    private fun migrateTo(version: String) {
        Flyway
            .configure()
            .dataSource(dataSource)
            .target(version)
            .load()
            .migrate()
    }

    private fun store(value: String) =
        jdbc.update(
            "INSERT INTO performance_snapshot (id, portfolio_id, valuation_date, market_value) " +
                "VALUES ('s1', 'p1', DATE '2024-01-02', $value)"
        )

    private fun storeIn(
        currency: String,
        value: String
    ) = jdbc.update(
        "INSERT INTO performance_snapshot (id, portfolio_id, currency, valuation_date, market_value) " +
            "VALUES ('$currency', 'p1', '$currency', DATE '2024-01-02', $value)"
    )

    private fun values() = jdbc.queryForList("SELECT market_value FROM performance_snapshot", BigDecimal::class.java)

    @Test
    fun `should drop snapshots replayed under the old rules`() {
        migrateTo("3")
        store("100")

        migrateTo("4")

        assertThat(values()).isEmpty()
    }

    @Test
    fun `should keep a snapshot at the precision it was worked out at`() {
        migrateTo("5")
        store("0.030068170000")

        assertThat(values().single()).isEqualByComparingTo("0.03006817")
    }

    @Test
    fun `should make room for a day whose value is not known, and drop what the old rules made of it`() {
        migrateTo("5")
        store("100")

        migrateTo("6")

        assertThat(values()).isEmpty()
        storeIn("USD", "NULL")
        assertThat(jdbc.queryForList("SELECT market_value FROM performance_snapshot").single().values)
            .containsOnlyNulls()
    }

    @Test
    fun `should make room for flows whose amount is not known`() {
        migrateTo("6")
        storeIn("USD", "100")
        val unknown = "external_cash_flow = NULL, net_contributions = NULL, cumulative_dividends = NULL"
        assertThat(jdbc.update("UPDATE performance_snapshot SET $unknown")).isEqualTo(1)
    }

    @Test
    fun `should keep income apart from dividends, and nothing that was stored as either before`() {
        migrateTo("5")
        store("100")
        migrateTo("6")

        storeIn("USD", "100")
        jdbc.update("UPDATE performance_snapshot SET cumulative_dividends = 20, cumulative_income = 50")

        assertThat(jdbc.queryForList("SELECT cumulative_income FROM performance_snapshot", BigDecimal::class.java))
            .singleElement()
            .satisfies({ assertThat(it).isEqualByComparingTo("50") })
    }

    @Test
    fun `should keep a portfolio's day in more than one currency`() {
        migrateTo("6")
        storeIn("USD", "100")
        storeIn("NZD", "160")

        assertThat(values()).hasSize(2)
    }
}