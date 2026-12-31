package com.beancounter.marketdata

import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.test.context.ContextConfigurationAttributes
import org.springframework.test.context.ContextCustomizer
import org.springframework.test.context.ContextCustomizerFactory
import org.springframework.test.context.MergedContextConfiguration
import java.util.UUID

/**
 * Gives every context of [SpringMvcDbTest] classes its own H2 database. The h2db profile names one for the whole JVM,
 * in which the rows of a context would be seen by all others.
 *
 * Classes that are configured alike share a context, and [FreshDatabaseListener] gives each of them the database as
 * it was when the context started.
 */
class OwnDatabaseContextCustomizerFactory : ContextCustomizerFactory {
    override fun createContextCustomizer(
        testClass: Class<*>,
        configAttributes: List<ContextConfigurationAttributes>
    ): ContextCustomizer? =
        OwnDatabaseContextCustomizer.takeIf { testClass.isAnnotationPresent(SpringMvcDbTest::class.java) }
}

/** An object, as a customizer is part of what tells contexts apart: one for each class would keep them from sharing. */
private object OwnDatabaseContextCustomizer : ContextCustomizer {
    override fun customizeContext(
        context: ConfigurableApplicationContext,
        mergedConfig: MergedContextConfiguration
    ) {
        // Without DB_CLOSE_DELAY it goes when the context closes its connections.
        val url = "jdbc:h2:mem:${UUID.randomUUID()};MODE=MySQL"
        // First, as the h2db profile sets the same key.
        context.environment.propertySources.addFirst(
            MapPropertySource("ownDatabase", mapOf("spring.datasource.url" to url))
        )
    }
}