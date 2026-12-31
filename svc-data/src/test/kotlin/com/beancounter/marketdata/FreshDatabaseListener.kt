package com.beancounter.marketdata

import org.springframework.cache.CacheManager
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestContext
import org.springframework.test.context.TestExecutionListener

/**
 * Gives a test class the database as it was when its context started, and empty caches, whichever classes used the
 * context before. Some keys are unique for everyone, as a transaction's caller reference is: a row another class left
 * would refuse this one's (#1081). Starting a context for each class did the same at several seconds a class (#1498).
 */
class FreshDatabaseListener : TestExecutionListener {
    override fun beforeTestClass(testContext: TestContext) {
        val context = testContext.applicationContext as ConfigurableApplicationContext
        if (context.containsBean(AT_START)) {
            context.getBean(AT_START, DatabaseCopy::class.java).restore()
            context.emptyCaches()
        } else {
            // Kept in the context, so that it goes when the context does.
            context.beanFactory.registerSingleton(AT_START, DatabaseCopy(context.getBean(JdbcTemplate::class.java)))
        }
    }

    private fun ApplicationContext.emptyCaches() =
        getBeanProvider(CacheManager::class.java).forEach { caches ->
            caches.cacheNames.forEach { caches.getCache(it)?.clear() }
        }

    private companion object {
        const val AT_START = "databaseAtStart"
    }
}

/** A copy of all rows of an H2 database, kept beside them in a schema of its own. */
class DatabaseCopy(
    private val jdbc: JdbcTemplate
) {
    private val tables =
        jdbc.queryForList(
            "select table_name from information_schema.tables " +
                "where table_schema = 'PUBLIC' and table_type = 'BASE TABLE'",
            String::class.java
        )

    init {
        jdbc.execute("create schema $COPY")
        tables.forEach { jdbc.execute("""create table $COPY."$it" as select * from public."$it"""") }
    }

    /** Sequences go on from where they are: Hibernate has handed out ids ahead. */
    fun restore() {
        jdbc.execute("set referential_integrity false")
        tables.forEach {
            jdbc.execute("""truncate table public."$it"""")
            jdbc.execute("""insert into public."$it" select * from $COPY."$it"""")
        }
        jdbc.execute("set referential_integrity true")
    }

    private companion object {
        const val COPY = "at_start"
    }
}