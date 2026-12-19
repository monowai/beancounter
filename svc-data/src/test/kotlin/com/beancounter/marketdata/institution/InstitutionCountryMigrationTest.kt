package com.beancounter.marketdata.institution

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the committed migration that gives an institution a country to the tables as
 * the earlier migrations left them. `@SpringMvcDbTest` contexts run with Flyway disabled,
 * so this is the only test that executes the file itself.
 */
class InstitutionCountryMigrationTest {
    private val migrationFile = "V66__institution_country.sql"

    private fun database(): JdbcTemplate {
        val dataSource =
            JdbcDataSource().apply {
                setUrl(
                    "jdbc:h2:mem:institution-country-${System.nanoTime()};MODE=MySQL;DB_CLOSE_DELAY=-1;" +
                        "NON_KEYWORDS=SYSTEM_USER"
                )
                user = "sa"
                password = ""
            }
        val db = JdbcTemplate(dataSource)
        db.execute("CREATE TABLE system_user (id VARCHAR(255) PRIMARY KEY)")
        db.execute(
            "CREATE TABLE institution (id VARCHAR(255) NOT NULL PRIMARY KEY, name VARCHAR(255) NOT NULL, " +
                "owner_id VARCHAR(255), " +
                "CONSTRAINT fk_institution_owner FOREIGN KEY (owner_id) REFERENCES system_user (id) " +
                "ON DELETE CASCADE, " +
                "CONSTRAINT uk_institution_owner_name UNIQUE (owner_id, name))"
        )
        db.execute(
            "CREATE TABLE accounting_type (id VARCHAR(255) NOT NULL PRIMARY KEY, " +
                "category VARCHAR(255) NOT NULL, currency_code VARCHAR(255) NOT NULL)"
        )
        db.execute(
            "CREATE TABLE asset (id VARCHAR(255) NOT NULL PRIMARY KEY, accounting_type_id VARCHAR(255), " +
                "institution_id VARCHAR(255))"
        )
        db.update("INSERT INTO system_user (id) VALUES ('owner')")
        listOf("SGD", "NZD", "EUR").forEach {
            db.update("INSERT INTO accounting_type (id, category, currency_code) VALUES (?, 'ACCOUNT', ?)", it, it)
        }
        return db
    }

    private fun institution(
        db: JdbcTemplate,
        id: String,
        vararg currencies: String?
    ) {
        db.update("INSERT INTO institution (id, name, owner_id) VALUES (?, ?, 'owner')", id, "Bank $id")
        currencies.forEachIndexed { i, currency ->
            db.update(
                "INSERT INTO asset (id, accounting_type_id, institution_id) VALUES (?, ?, ?)",
                "$id-$i",
                currency,
                id
            )
        }
    }

    private fun migrate(db: JdbcTemplate) {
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
            .forEach { db.execute(it) }
    }

    private fun countries(db: JdbcTemplate): Map<String, String?> =
        db
            .queryForList("SELECT id, country_code FROM institution")
            .associate { it["id"] as String to it["country_code"] as String? }

    @Test
    fun `should infer a country only where every asset maps to the same one`() {
        val db = database()
        institution(db, "single", "SGD", "SGD")
        institution(db, "mixed", "SGD", "NZD")
        institution(db, "euro", "EUR")
        institution(db, "partly-euro", "NZD", "EUR")
        institution(db, "untyped", "SGD", null)
        institution(db, "empty")

        migrate(db)

        assertThat(countries(db))
            .containsEntry("single", "SG")
            .containsEntry("mixed", null)
            .containsEntry("euro", null)
            .containsEntry("partly-euro", null)
            .containsEntry("untyped", null)
            .containsEntry("empty", null)
    }

    @Test
    fun `should change nothing when run again and keep a country already set`() {
        val db = database()
        institution(db, "single", "NZD")
        institution(db, "empty")
        migrate(db)
        db.update("UPDATE institution SET country_code = 'AU' WHERE id = 'single'")
        db.update("UPDATE institution SET country_code = 'GB' WHERE id = 'empty'")

        migrate(db)

        assertThat(countries(db)).containsEntry("single", "AU").containsEntry("empty", "GB")
    }

    @Test
    fun `should allow one owner the same name in two countries but not twice in one`() {
        val db = database()
        migrate(db)
        val insert = "INSERT INTO institution (id, name, owner_id, country_code) VALUES (?, 'Same Bank', 'owner', ?)"

        db.update(insert, "sg", "SG")
        db.update(insert, "gb", "GB")

        assertThatThrownBy { db.update(insert, "sg-again", "SG") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
        assertThat(countries(db)).containsOnlyKeys("sg", "gb")
    }
}