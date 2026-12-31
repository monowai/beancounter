package com.beancounter.marketdata.isolation

import com.beancounter.marketdata.DatabaseCopy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

class DatabaseCopyTest {
    private val jdbc =
        JdbcTemplate(DriverManagerDataSource("jdbc:h2:mem:copy;DB_CLOSE_DELAY=-1;MODE=MySQL")).apply {
            execute("drop all objects")
            execute("create table owner (id varchar primary key, name varchar)")
            execute("create table held (id int auto_increment primary key, owner varchar references owner (id))")
            update("insert into owner values ('first', 'before')")
            update("insert into held (owner) values ('first')")
        }

    @Test
    fun `should put back what was changed, removed and added since`() {
        val atStart = DatabaseCopy(jdbc)
        jdbc.update("delete from held")
        jdbc.update("update owner set name = 'after'")
        jdbc.update("insert into owner values ('second', 'added')")
        jdbc.update("insert into held (owner) values ('second')")

        repeat(2) { atStart.restore() }

        assertThat(jdbc.queryForList("select id, name from owner").map { it.values.toList() })
            .containsExactly(listOf("first", "before"))
        assertThat(jdbc.queryForList("select owner from held", String::class.java)).containsExactly("first")
    }

    @Test
    fun `should still hold rows to what they refer to`() {
        DatabaseCopy(jdbc).restore()

        assertThrows<DataIntegrityViolationException> { jdbc.update("insert into held (owner) values ('nobody')") }
    }
}