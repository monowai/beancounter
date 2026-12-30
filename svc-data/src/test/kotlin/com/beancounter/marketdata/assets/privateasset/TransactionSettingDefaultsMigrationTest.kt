package com.beancounter.marketdata.assets.privateasset

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/** Applies the migration to the table as Hibernate creates it: both columns NOT NULL, without a default. */
class TransactionSettingDefaultsMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should take a new config that says nothing about the setting, and keep the stored ones`(mode: String) {
        val jdbcTemplate =
            JdbcTemplate(
                JdbcDataSource().apply {
                    setUrl("jdbc:h2:mem:transaction-setting-${System.nanoTime()};MODE=$mode;DB_CLOSE_DELAY=-1")
                    user = "sa"
                    password = ""
                }
            )
        jdbcTemplate.execute(
            "CREATE TABLE private_asset_config (asset_id VARCHAR(255) PRIMARY KEY, " +
                "transaction_day_of_month INT NOT NULL, auto_generate_transactions BOOLEAN NOT NULL)"
        )
        jdbcTemplate.update("INSERT INTO private_asset_config VALUES ('stored', 15, TRUE)")

        ClassPathResource("db/migration/V73__private_asset_transaction_setting_defaults.sql")
            .inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .useLines { lines -> lines.filterNot { it.startsWith("--") }.joinToString("\n") }
            .split(";")
            .filter { it.isNotBlank() }
            .forEach(jdbcTemplate::execute)
        jdbcTemplate.update("INSERT INTO private_asset_config (asset_id) VALUES ('new')")

        val settings =
            jdbcTemplate.query("SELECT * FROM private_asset_config") { row, _ ->
                row.getString(1) to listOf(row.getInt(2), row.getBoolean(3))
            }
        assertThat(settings).containsExactlyInAnyOrder("stored" to listOf(15, true), "new" to listOf(1, false))
    }
}