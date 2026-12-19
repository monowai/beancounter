package com.beancounter.marketdata.institution

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the committed migration that lets an institution have no owner to the
 * `institution` table as its own migration created it. `@SpringMvcDbTest` contexts run
 * with Flyway disabled, so this is the only test that executes the file itself: an
 * ownerless row is accepted, existing rows keep their owner, and a re-run is a no-op.
 */
class InstitutionSharedCatalogueMigrationTest {
    private val migrationFile = "V65__institution_shared_catalogue.sql"

    private fun database(): JdbcTemplate {
        val dataSource =
            JdbcDataSource().apply {
                setUrl(
                    "jdbc:h2:mem:institution-shared-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1;" +
                        "NON_KEYWORDS=SYSTEM_USER"
                )
                user = "sa"
                password = ""
            }
        val jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute("CREATE TABLE system_user (id VARCHAR(255) PRIMARY KEY)")
        jdbcTemplate.execute(
            "CREATE TABLE institution (id VARCHAR(255) NOT NULL PRIMARY KEY, name VARCHAR(255) NOT NULL, " +
                "owner_id VARCHAR(255) NOT NULL, " +
                "CONSTRAINT fk_institution_owner FOREIGN KEY (owner_id) REFERENCES system_user (id) " +
                "ON DELETE CASCADE, " +
                "CONSTRAINT uk_institution_owner_name UNIQUE (owner_id, name))"
        )
        jdbcTemplate.update("INSERT INTO system_user (id) VALUES ('owner')")
        jdbcTemplate.update("INSERT INTO institution (id, name, owner_id) VALUES ('mine', 'My Bank', 'owner')")
        return jdbcTemplate
    }

    private fun migrate(jdbcTemplate: JdbcTemplate) {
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

    private fun owners(jdbcTemplate: JdbcTemplate): Map<String, String?> =
        jdbcTemplate
            .queryForList("SELECT id, owner_id FROM institution")
            .associate { it["id"] as String to it["owner_id"] as String? }

    @Test
    fun `should accept an institution with no owner and leave existing ones owned`() {
        val jdbcTemplate = database()

        migrate(jdbcTemplate)
        jdbcTemplate.update("INSERT INTO institution (id, name, owner_id) VALUES ('shared', 'Shared Bank', NULL)")

        assertThat(owners(jdbcTemplate)).containsEntry("mine", "owner").containsEntry("shared", null)
    }

    @Test
    fun `should change nothing when run again and still remove a private institution with its owner`() {
        val jdbcTemplate = database()
        migrate(jdbcTemplate)
        jdbcTemplate.update("INSERT INTO institution (id, name, owner_id) VALUES ('shared', 'Shared Bank', NULL)")

        migrate(jdbcTemplate)
        jdbcTemplate.update("DELETE FROM system_user WHERE id = 'owner'")

        assertThat(owners(jdbcTemplate)).containsOnlyKeys("shared")
    }
}