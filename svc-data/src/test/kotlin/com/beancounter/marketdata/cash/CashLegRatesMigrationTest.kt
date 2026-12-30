package com.beancounter.marketdata.cash

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.sql.Date
import java.time.LocalDate

/**
 * Applies the migration that gives automatic cash legs the rates of the day they are on to minimal tables, in the
 * MySQL mode the service tests run in and in PostgreSQL mode. Every case applies the file twice: the second run
 * must change nothing.
 *
 * USD 1 buys EUR 0.80 and NZD 1.60 on the day of the trade, and EUR 0.90 and NZD 1.80 on the day it settles.
 */
class CashLegRatesMigrationTest {
    private val traded = LocalDate.of(2026, 3, 6)
    private val settled = LocalDate.of(2026, 3, 10)

    private val statements: List<String> by lazy {
        ClassPathResource("db/migration/V76__auto_settle_leg_rates.sql")
            .inputStream
            .bufferedReader()
            .use { it.readLines() }
            .filterNot { it.trim().startsWith("--") }
            .joinToString("\n")
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /** Both portfolios are kept in NZD, with EUR as their base. Every leg starts with rates of 9. */
    private fun database(
        mode: String,
        ratesOn: List<LocalDate> = listOf(traded, settled)
    ): JdbcTemplate {
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:leg-rates-${System.nanoTime()};MODE=$mode;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val db = JdbcTemplate(dataSource)
        db.execute("CREATE TABLE portfolio (id VARCHAR(255), currency_code VARCHAR(255), base_code VARCHAR(255))")
        db.execute("INSERT INTO portfolio VALUES ('own', 'NZD', 'EUR')")
        db.execute(
            "CREATE TABLE fx_rate (from_id VARCHAR(255), to_id VARCHAR(255), date DATE, rate DECIMAL(15, 6), " +
                "provider VARCHAR(50))"
        )
        db.execute("INSERT INTO fx_rate VALUES ('USD', 'USD', DATE '1900-01-01', 1, 'FRANKFURTER')")
        ratesOn.forEach { day ->
            db.rate("EUR", day, if (day < settled) "0.80" else "0.90")
            db.rate("NZD", day, if (day < settled) "1.60" else "1.80")
        }
        db.execute(
            "CREATE TABLE trn (id VARCHAR(255) PRIMARY KEY, provider VARCHAR(255), settles_trn_id VARCHAR(255), " +
                "portfolio_id VARCHAR(255), trade_date DATE, settle_date DATE, trade_currency_code VARCHAR(255), " +
                "trade_portfolio_rate DECIMAL(10, 6), trade_base_rate DECIMAL(10, 6))"
        )
        return db
    }

    private fun JdbcTemplate.rate(
        currency: String,
        date: LocalDate,
        rate: String
    ) = update(
        "INSERT INTO fx_rate VALUES ('USD', ?, ?, ?, 'FRANKFURTER')",
        currency,
        Date.valueOf(date),
        rate.toBigDecimal()
    )

    private fun JdbcTemplate.trn(
        id: String,
        currency: String = "GBP",
        tradeDate: LocalDate = traded,
        settleDate: LocalDate? = settled,
        settles: String? = null,
        provider: String = "BC"
    ) = update(
        "INSERT INTO trn VALUES (?, ?, ?, 'own', ?, ?, ?, 9, 9)",
        id,
        provider,
        settles,
        Date.valueOf(tradeDate),
        settleDate?.let(Date::valueOf),
        currency
    )

    private fun JdbcTemplate.leg(
        id: String,
        currency: String,
        tradeDate: LocalDate = traded,
        settleDate: LocalDate? = settled,
        settles: String = "trade"
    ) = trn(id, currency, tradeDate, settleDate, settles, provider = "BC-AUTO")

    /** Each entry's rates into the portfolio's currency and its base, once the file ran, and again. */
    private fun JdbcTemplate.migrated(): Map<String, Pair<String, String>> {
        fun rates() =
            queryForList("SELECT * FROM trn").associate {
                it["ID"].toString() to (it.plain("TRADE_PORTFOLIO_RATE") to it.plain("TRADE_BASE_RATE"))
            }
        statements.forEach { execute(it) }
        val once = rates()
        statements.forEach { execute(it) }
        assertThat(rates()).isEqualTo(once)
        return once
    }

    private fun Map<String, Any?>.plain(column: String) =
        (get(column) as BigDecimal).stripTrailingZeros().toPlainString()

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should give a leg the rates of the day its money moves`(mode: String) {
        val db = database(mode)
        db.trn("trade")
        db.leg("on-trade-date", "USD")
        db.leg("on-settle-date", "USD", tradeDate = settled)
        db.leg("in-base", "EUR")
        db.leg("in-portfolio-currency", "NZD")

        val rates = db.migrated()

        assertThat(rates["on-trade-date"]).isEqualTo("1.6" to "0.8")
        assertThat(rates["on-settle-date"]).isEqualTo("1.8" to "0.9")
        // A rate into the leg's own currency is left as it was.
        assertThat(rates["in-base"]).isEqualTo("2" to "9")
        assertThat(rates["in-portfolio-currency"]).isEqualTo("9" to "0.5")
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave what a person entered, and the legs of a trade settled on the day itself`(mode: String) {
        val db = database(mode)
        db.trn("trade", "USD")
        db.trn("by-hand", "USD", settles = "trade")
        db.trn("same-day", settleDate = traded)
        db.leg("same-day-leg", "USD", settleDate = traded, settles = "same-day")
        db.trn("no-settle-date", settleDate = null)
        db.leg("no-settle-date-leg", "USD", settleDate = null, settles = "no-settle-date")
        db.leg("of-no-known-trade", "USD", settles = "gone")

        assertThat(db.migrated().values).hasSize(7).containsOnly("9" to "9")
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should take the last rates of at most ten days before`(mode: String) {
        listOf(10L to ("1.6" to "0.8"), 11L to ("0" to "0")).forEach { (days, expected) ->
            val db = database(mode, ratesOn = listOf(traded.minusDays(days), settled))
            db.trn("trade")
            db.leg("leg", "USD")

            assertThat(db.migrated()["leg"]).isEqualTo(expected)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should take a rate stored as zero for one that is not known`(mode: String) {
        val db = database(mode)
        db.rate("GBP", traded, "0")
        db.trn("trade")
        db.leg("leg", "GBP")

        assertThat(db.migrated()["leg"]).isEqualTo("0" to "0")
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave a rate unknown that the day has none of`(mode: String) {
        val db = database(mode)
        db.trn("trade")
        db.leg("leg", "GBP")
        db.rate("GBP", traded.minusDays(1), "0.75")

        assertThat(db.migrated()["leg"]).isEqualTo("0" to "0")
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should count the legs for the log`(mode: String) {
        val db = database(mode)
        db.trn("trade")
        db.leg("rated", "USD")
        db.leg("unrated", "GBP")
        db.trn("by-hand", "USD", settles = "trade")
        val count = statements.indexOfFirst { it.startsWith("SELECT") }

        statements.take(count).forEach { db.execute(it) }

        assertThat(db.queryForMap(statements[count]).values.map { "$it" }).containsExactly("2", "1")
    }
}