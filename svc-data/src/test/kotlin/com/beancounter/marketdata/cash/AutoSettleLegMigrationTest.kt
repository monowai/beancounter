package com.beancounter.marketdata.cash

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets
import java.sql.Date
import java.time.LocalDate

/**
 * Applies the migration that links auto-settle legs to their trade, and dates them on it, to minimal H2 `trn` and
 * `portfolio` tables, in the MySQL mode the service tests run in and in PostgreSQL mode. Only a leg
 * that is sure to be one trade's changes. Every case applies the file twice: the second run must
 * change nothing.
 */
class AutoSettleLegMigrationTest {
    private val traded = LocalDate.of(2026, 3, 6)
    private val settled = LocalDate.of(2026, 3, 10)

    private val statements: List<String> by lazy {
        val resource = ClassPathResource("db/migration/V71__auto_settle_legs_of_one_trade.sql")
        assertThat(resource.exists()).isTrue()
        resource.inputStream
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readLines() }
            .filterNot { it.trim().startsWith("--") }
            .joinToString("\n")
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /** Owner "ann" keeps cash in "ann-cash"; "bob" in "bob-cash". */
    private fun database(mode: String): JdbcTemplate {
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:auto-settle-date-${System.nanoTime()};MODE=$mode;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        val db = JdbcTemplate(dataSource)
        db.execute("CREATE TABLE portfolio (id VARCHAR(255) PRIMARY KEY, owner_id VARCHAR(255))")
        db.execute(
            "CREATE TABLE trn (id VARCHAR(255) PRIMARY KEY, trn_type VARCHAR(255), provider VARCHAR(255), " +
                "batch VARCHAR(255), caller_id VARCHAR(255), portfolio_id VARCHAR(255), " +
                "trade_date DATE, settle_date DATE, asset_id VARCHAR(255), trade_amount DECIMAL(19, 4), " +
                "status VARCHAR(255) DEFAULT 'SETTLED', " +
                "CONSTRAINT uk_trn_caller UNIQUE (provider, batch, caller_id))"
        )
        db.execute(
            "CREATE TABLE portfolio_share (portfolio_id VARCHAR(255), shared_with_id VARCHAR(255), " +
                "access_level VARCHAR(20), status VARCHAR(32))"
        )
        listOf("ann", "bob").forEach { owner ->
            listOf(owner, "$owner-other", "$owner-cash").forEach {
                db.update("INSERT INTO portfolio (id, owner_id) VALUES (?, ?)", it, owner)
            }
        }
        return db
    }

    private fun JdbcTemplate.trade(
        id: String,
        callerId: String,
        portfolio: String = "ann",
        date: LocalDate = traded,
        provider: String? = "BC"
    ) = insert(id, provider, "batch-$id", callerId, portfolio, date, settled)

    /** The pair of the trade [callerId]: [id]-own in the trade's portfolio, [id]-cash in the funding one. */
    private fun JdbcTemplate.pair(
        id: String,
        callerId: String,
        own: String = "ann",
        cash: String = "ann-cash",
        date: LocalDate = settled,
        withdrawn: String = "100"
    ) {
        insert("$id-own", "BC-AUTO", callerId, "$id-own", own, date, null, "DEPOSIT")
        insert("$id-cash", "BC-AUTO", callerId, "$id-cash", cash, date, null, "WITHDRAWAL", withdrawn)
    }

    /** Lets ann use bob's funding portfolio. */
    private fun JdbcTemplate.share(
        access: String = "FULL",
        status: String = "ACTIVE"
    ) = update("INSERT INTO portfolio_share VALUES ('bob-cash', 'ann', ?, ?)", access, status)

    private fun JdbcTemplate.insert(
        id: String,
        provider: String?,
        batch: String,
        callerId: String,
        portfolio: String,
        date: LocalDate,
        settles: LocalDate?,
        type: String = "BUY",
        amount: String = "100"
    ) = update(
        "INSERT INTO trn (id, trn_type, provider, batch, caller_id, portfolio_id, trade_date, settle_date, " +
            "trade_amount, asset_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'usd')",
        id,
        type,
        provider,
        batch,
        callerId,
        portfolio,
        Date.valueOf(date),
        settles?.let(Date::valueOf),
        amount.toBigDecimal()
    )

    private fun JdbcTemplate.migrateTwice() {
        statements.forEach { execute(it) }
        val once = rows() to links()
        statements.forEach { execute(it) }
        assertThat(rows() to links()).isEqualTo(once)
    }

    /** The trade each linked leg names. */
    private fun JdbcTemplate.links(): Map<String, String> =
        queryForList("SELECT id, settles_trn_id FROM trn WHERE settles_trn_id IS NOT NULL").associate {
            it["ID"].toString() to it["SETTLES_TRN_ID"].toString()
        }

    /** Each row's trade date and settle date. */
    private fun JdbcTemplate.rows(): Map<String, Pair<LocalDate, LocalDate?>> =
        queryForList("SELECT id, trade_date, settle_date FROM trn").associate {
            it["ID"].toString() to
                ((it["TRADE_DATE"] as Date).toLocalDate() to (it["SETTLE_DATE"] as Date?)?.toLocalDate())
        }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should move both legs to the trade date and keep the day they settled`(mode: String) {
        val db = database(mode)
        db.trade("buy", "c1")
        db.pair("buy", "c1")
        db.trade("no-provider", "c2", provider = null)
        db.pair("no-provider", "c2")

        db.migrateTwice()

        assertThat(db.rows().filterKeys { it.endsWith("-own") || it.endsWith("-cash") })
            .hasSize(4)
            .allSatisfy { _, dates -> assertThat(dates).isEqualTo(traded to settled) }
        assertThat(db.rows().getValue("buy")).isEqualTo(traded to settled)
        assertThat(db.links()).isEqualTo(
            listOf("buy", "no-provider").flatMap { listOf("$it-own" to it, "$it-cash" to it) }.toMap()
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should date each owner's legs by that owner's trade when they share a caller id`(mode: String) {
        val db = database(mode)
        db.trade("ann-buy", "shared")
        db.pair("ann-buy", "shared")
        db.trade("bob-buy", "shared", "bob", traded.minusDays(30))
        db.pair("bob-buy", "shared", "bob", "bob-cash")

        db.migrateTwice()

        val rows = db.rows()
        assertThat(rows.getValue("ann-buy-own")).isEqualTo(traded to settled)
        assertThat(rows.getValue("ann-buy-cash")).isEqualTo(traded to settled)
        assertThat(rows.getValue("bob-buy-own")).isEqualTo(traded.minusDays(30) to settled)
        assertThat(rows.getValue("bob-buy-cash")).isEqualTo(traded.minusDays(30) to settled)
        assertThat(db.links()).isEqualTo(
            listOf("ann-buy", "bob-buy").flatMap { listOf("$it-own" to it, "$it-cash" to it) }.toMap()
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave every leg that is not sure to be one trade's`(mode: String) {
        val db = database(mode)
        db.pair("no-trade", "gone")
        db.trade("bob-only", "bobs", "bob")
        db.pair("bob-only", "bobs")
        db.trade("first", "twice")
        db.trade("second", "twice", "ann-other", traded.minusDays(1))
        db.pair("twice", "twice")
        db.trade("ann-half", "half")
        db.trade("bob-half", "half", "bob")
        db.insert("half", "BC-AUTO", "half", "half", "ann", settled, null, "DEPOSIT")
        val before = db.rows()

        db.migrateTwice()

        assertThat(db.rows()).isEqualTo(before)
        assertThat(db.links()).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should link every leg with a caller id that one trade alone has`(mode: String) {
        val db = database(mode)
        db.trade("moved", "elsewhere", "ann-other")
        db.pair("moved", "elsewhere")
        db.share()
        db.trade("two-owners", "split")
        db.pair("two-owners", "split", cash = "bob-cash")
        db.trade("half", "half")
        db.insert("half-own", "BC-AUTO", "half", "half-own", "ann", settled, null, "DEPOSIT")

        db.migrateTwice()

        val legs = listOf("moved-own", "moved-cash", "two-owners-own", "two-owners-cash", "half-own")
        assertThat(db.links()).isEqualTo(legs.associateWith { it.substringBeforeLast("-") })
        assertThat(db.rows().filterKeys { it in legs }.values).containsOnly(traded to settled)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should leave another owner's pair when its trade is gone`(mode: String) {
        val db = database(mode)
        db.trade("ann-buy", "shared")
        db.pair("ann-buy", "shared")
        db.pair("gone", "shared", "bob", "bob-cash")

        db.migrateTwice()

        assertThat(db.links()).isEqualTo(mapOf("ann-buy-own" to "ann-buy", "ann-buy-cash" to "ann-buy"))
        assertThat(db.rows().filterKeys { it.startsWith("gone") }.values).containsOnly(settled to null)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should link no leg when the other half of its pair is in doubt`(mode: String) {
        fun assertUntouched(arrange: JdbcTemplate.() -> Unit) {
            val db = database(mode)
            db.trade("ann-buy", "shared")
            db.arrange()
            val before = db.rows()

            db.migrateTwice()

            assertThat(db.rows()).isEqualTo(before)
            assertThat(db.links()).isEmpty()
        }
        assertUntouched {
            share()
            pair("ann-buy", "shared", cash = "bob-cash")
            pair("gone", "shared", "bob", "bob-cash")
        }
        assertUntouched {
            share()
            pair("ann-buy", "shared", cash = "bob-cash", withdrawn = "101")
        }
        assertUntouched { pair("ann-buy", "shared", cash = "bob-cash") }
        assertUntouched {
            share(access = "VIEW")
            pair("ann-buy", "shared", cash = "bob-cash")
        }
        assertUntouched {
            share(status = "REVOKED")
            pair("ann-buy", "shared", cash = "bob-cash")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should link the pair of a trade that moved portfolio when another owner has its caller id`(mode: String) {
        val db = database(mode)
        db.trade("moved", "shared", "ann-other")
        db.pair("moved", "shared")
        db.trade("bob-buy", "shared", "bob")

        db.migrateTwice()

        assertThat(db.links()).isEqualTo(mapOf("moved-own" to "moved", "moved-cash" to "moved"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should only link a leg already on the trade date and leave one that is not auto-settled`(mode: String) {
        val db = database(mode)
        db.trade("buy", "c1")
        db.pair("buy", "c1", date = traded)
        db.insert("by-hand", "BC", "c1", "by-hand", "ann", settled, null)
        val before = db.rows()

        db.migrateTwice()

        assertThat(db.rows()).isEqualTo(before)
        assertThat(db.links()).isEqualTo(mapOf("buy-own" to "buy", "buy-cash" to "buy"))
    }

    private fun JdbcTemplate.balance(
        portfolio: String,
        date: LocalDate
    ) = insert("balance-$portfolio-$date", "BC", "balances", "$portfolio-$date", portfolio, date, null, "BALANCE")

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should keep the settle date when the funding balance was set before it`(mode: String) {
        listOf(traded, settled.minusDays(1)).forEach { set ->
            val db = database(mode)
            db.trade("buy", "c1")
            db.pair("buy", "c1")
            db.balance("ann-cash", set)

            db.migrateTwice()

            assertThat(db.rows().filterKeys { it in setOf("buy-own", "buy-cash") }.values)
                .hasSize(2)
                .containsOnly(settled to settled)
            assertThat(db.links()).hasSize(2)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should move to the trade date when a balance was set outside those days or not settled`(mode: String) {
        val db = database(mode)
        db.trade("buy", "c1")
        db.pair("buy", "c1")
        db.balance("ann-cash", traded.minusDays(1))
        db.balance("ann-cash", settled)
        db.balance("bob-cash", traded)
        db.balance("ann-cash", traded)
        db.update("UPDATE trn SET status = 'PROPOSED' WHERE id = ?", "balance-ann-cash-$traded")

        db.migrateTwice()

        assertThat(db.rows().filterKeys { it in setOf("buy-own", "buy-cash") }.values)
            .hasSize(2)
            .containsOnly(traded to settled)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MySQL", "PostgreSQL"])
    fun `should move the trade's own leg when its portfolio's balance was set between too`(mode: String) {
        val db = database(mode)
        db.trade("buy", "c1")
        db.pair("buy", "c1")
        db.balance("ann-cash", traded)
        db.balance("ann", traded)

        db.migrateTwice()

        assertThat(db.rows().getValue("buy-own")).isEqualTo(traded to settled)
        assertThat(db.rows().getValue("buy-cash")).isEqualTo(settled to settled)
    }
}