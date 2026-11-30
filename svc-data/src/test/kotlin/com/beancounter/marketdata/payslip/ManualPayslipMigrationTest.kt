package com.beancounter.marketdata.payslip

import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.charset.StandardCharsets

/**
 * Applies the manual payslip backfill to a minimal H2 trn table (PostgreSQL mode). Old manual
 * payslips are legs saved together under provider 'BC'; the migration tags each unambiguous group
 * as a payslip keyed by its salary leg, and leaves ambiguous groups and existing payslips alone.
 */
class ManualPayslipMigrationTest {
    private lateinit var jdbcTemplate: JdbcTemplate

    private val statements: List<String> by lazy {
        val resource = ClassPathResource("db/migration/V57__tag_manual_payslips.sql")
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

    @BeforeEach
    fun schema() {
        val dataSource =
            JdbcDataSource().apply {
                setUrl("jdbc:h2:mem:manual-payslip-${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                user = "sa"
                password = ""
            }
        jdbcTemplate = JdbcTemplate(dataSource)
        jdbcTemplate.execute(
            "CREATE TABLE trn (" +
                "id VARCHAR(255) PRIMARY KEY, provider VARCHAR(255), batch VARCHAR(255), " +
                "caller_id VARCHAR(255), trn_type VARCHAR(255), comments VARCHAR(255), " +
                "trade_date DATE, portfolio_id VARCHAR(255), asset_id VARCHAR(255), cash_asset_id VARCHAR(255), " +
                "CONSTRAINT uk_trn_caller UNIQUE (provider, batch, caller_id))"
        )
    }

    private fun migrate() = statements.forEach { jdbcTemplate.execute(it) }

    private fun insert(
        id: String,
        trnType: String,
        comments: String,
        portfolio: String = "pf",
        tradeDate: String = "2026-03-25",
        batch: String = "20260326",
        provider: String = "BC",
        callerId: String = "random-$id",
        asset: String = if (trnType == "ADD") "cpf" else "cash",
        cashAsset: String? = if (trnType == "ADD") null else "cash"
    ) = jdbcTemplate.update(
        "INSERT INTO trn (id, provider, batch, caller_id, trn_type, comments, trade_date, portfolio_id, " +
            "asset_id, cash_asset_id) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS DATE), ?, ?, ?)",
        id,
        provider,
        batch,
        callerId,
        trnType,
        comments,
        tradeDate,
        portfolio,
        asset,
        cashAsset
    )

    private fun fullPayslip(
        prefix: String,
        portfolio: String = "pf"
    ) {
        insert("$prefix-salary", "INCOME", "Salary", portfolio)
        insert("$prefix-employee", "DEDUCTION", "Employee CPF contribution", portfolio)
        insert("$prefix-tax", "DEDUCTION", "Tax", portfolio)
        insert("$prefix-cpf", "ADD", "CPF contribution", portfolio)
    }

    private fun ref(id: String): List<String> =
        jdbcTemplate.queryForObject(
            "SELECT provider, batch, caller_id FROM trn WHERE id = ?",
            { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3)) },
            id
        ) ?: emptyList()

    private fun refs(): Map<String, List<String>> =
        jdbcTemplate
            .queryForList("SELECT id FROM trn", String::class.java)
            .filterNotNull()
            .associateWith { ref(it) }

    @Test
    fun `should tag a full four-leg payslip by its salary leg and pay date`() {
        fullPayslip("a")

        migrate()

        assertThat(ref("a-salary")).containsExactly("PAYSLIP", "a-salary", "2026-03-25-1")
        assertThat(ref("a-employee")).containsExactly("PAYSLIP", "a-salary", "2026-03-25-2")
        assertThat(ref("a-tax")).containsExactly("PAYSLIP", "a-salary", "2026-03-25-3")
        assertThat(ref("a-cpf")).containsExactly("PAYSLIP", "a-salary", "2026-03-25-4")
    }

    @Test
    fun `should tag a salary-only payslip and leave unrelated legs in the same batch alone`() {
        insert("b-salary", "INCOME", "Salary")
        insert("b-other", "DEDUCTION", "Groceries")

        migrate()

        assertThat(ref("b-salary")).containsExactly("PAYSLIP", "b-salary", "2026-03-25-1")
        assertThat(ref("b-other")).containsExactly("BC", "20260326", "random-b-other")
    }

    @Test
    fun `should leave a group with two salary legs untouched`() {
        insert("c-salary-1", "INCOME", "Salary")
        insert("c-salary-2", "INCOME", "Salary")
        insert("c-tax", "DEDUCTION", "Tax")

        migrate()

        assertThat(refs().values.map { it.first() }.toSet()).containsExactly("BC")
    }

    @Test
    fun `should skip a sibling kind that appears twice but tag the rest of the group`() {
        insert("d-salary", "INCOME", "Salary")
        insert("d-tax-1", "DEDUCTION", "Tax")
        insert("d-tax-2", "DEDUCTION", "Tax")

        migrate()

        assertThat(ref("d-salary").first()).isEqualTo("PAYSLIP")
        assertThat(ref("d-tax-1").first()).isEqualTo("BC")
        assertThat(ref("d-tax-2").first()).isEqualTo("BC")
    }

    @Test
    fun `should keep groups in other portfolios and dates apart`() {
        fullPayslip("e", portfolio = "pf-1")
        fullPayslip("f", portfolio = "pf-2")

        migrate()

        assertThat(ref("e-tax")).containsExactly("PAYSLIP", "e-salary", "2026-03-25-3")
        assertThat(ref("f-tax")).containsExactly("PAYSLIP", "f-salary", "2026-03-25-3")
    }

    @Test
    fun `should leave legs already recorded as a payslip untouched`() {
        insert("g-salary", "INCOME", "Salary", provider = "PAYSLIP", batch = "recurring", callerId = "2026-03-25-1")
        insert("g-tax", "DEDUCTION", "Tax", provider = "PAYSLIP", batch = "recurring", callerId = "2026-03-25-3")

        migrate()

        assertThat(ref("g-salary")).containsExactly("PAYSLIP", "recurring", "2026-03-25-1")
        assertThat(ref("g-tax")).containsExactly("PAYSLIP", "recurring", "2026-03-25-3")
    }

    @Test
    fun `should change nothing when run again`() {
        fullPayslip("h")
        insert("i-salary-1", "INCOME", "Salary", batch = "20260401")
        insert("i-salary-2", "INCOME", "Salary", batch = "20260401")
        migrate()
        val first = refs()

        migrate()

        assertThat(refs()).isEqualTo(first)
    }
}