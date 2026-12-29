package com.beancounter.marketdata.assets.accountnumber

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the committed migration to an asset table as the earlier ones left it. `@SpringMvcDbTest`
 * contexts run with Flyway disabled, so this is the only test that executes the file itself.
 */
class AccountNumberMigrationTest {
    @Test
    fun `should hold a number as long as the service accepts, and lose it with its asset`() {
        val db =
            JdbcTemplate(
                JdbcDataSource().apply {
                    setUrl("jdbc:h2:mem:account-number-${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                    user = "sa"
                    password = ""
                }
            )
        db.execute("CREATE TABLE asset (id VARCHAR(255) NOT NULL PRIMARY KEY)")
        db.update("INSERT INTO asset (id) VALUES ('a1')")
        db.execute(
            ClassPathResource("db/migration/V70__asset_account_number.sql").getContentAsString(StandardCharsets.UTF_8)
        )
        val longest = "1".repeat(AssetAccountNumber.MAX_LENGTH)

        db.update("INSERT INTO asset_account_number (asset_id, account_number) VALUES ('a1', ?)", longest)
        assertThat(db.queryForObject("SELECT account_number FROM asset_account_number", String::class.java))
            .isEqualTo(longest)

        db.update("DELETE FROM asset")
        assertThat(db.queryForObject("SELECT count(*) FROM asset_account_number", Int::class.java)).isZero()
    }
}