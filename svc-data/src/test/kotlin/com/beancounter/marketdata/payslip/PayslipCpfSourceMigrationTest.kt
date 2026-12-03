package com.beancounter.marketdata.payslip

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the committed `trn.cpf_source` migration twice to a minimal H2 `trn` table.
 * `@SpringMvcDbTest` contexts take their schema from `ddl-auto`, so this is the only test that
 * runs the file. Rows that predate the column read back with no source.
 */
class PayslipCpfSourceMigrationTest {
    private val migrationFile = "V59__trn_cpf_source.sql"

    @Test
    fun `should add a nullable cpf source leaving existing transactions without one`() {
        val resource = ClassPathResource("db/migration/$migrationFile")
        assertThat(resource.exists())
            .withFailMessage("Migration file db/migration/%s not found on classpath", migrationFile)
            .isTrue()
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:trn-cpf-source-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute("CREATE TABLE trn (id VARCHAR(255) PRIMARY KEY)")
        jdbcTemplate.update("INSERT INTO trn (id) VALUES ('existing')")

        val sql = resource.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        // Applied twice: ddl-auto may have added the column first.
        repeat(2) {
            sql
                .lines()
                .filterNot { it.trim().startsWith("--") }
                .joinToString("\n")
                .split(";")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { jdbcTemplate.execute(it) }
        }
        jdbcTemplate.update("INSERT INTO trn (id, cpf_source) VALUES ('calculated', 'CALCULATED')")

        assertThat(jdbcTemplate.queryForList("SELECT id, cpf_source FROM trn ORDER BY id"))
            .containsExactly(
                mapOf("ID" to "calculated", "CPF_SOURCE" to "CALCULATED"),
                mapOf("ID" to "existing", "CPF_SOURCE" to null)
            )
    }
}