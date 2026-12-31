package com.beancounter.marketdata

import org.junit.jupiter.api.Tag
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestExecutionListeners
import org.springframework.test.context.TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS
import kotlin.annotation.AnnotationRetention.RUNTIME
import kotlin.annotation.AnnotationTarget.CLASS

/**
 * Runs a class against the whole service and a database of its own; see [FreshDatabaseListener]. Classes with the same
 * mocks and settings share a Spring context, and starting one takes most of the time: use the mocks others use.
 */
@Target(CLASS)
@Retention(RUNTIME)
@SpringBootTest
@AutoConfigureMockMvc
@TestExecutionListeners(FreshDatabaseListener::class, mergeMode = MERGE_WITH_DEFAULTS)
@Tag("db")
// Slow!
@ActiveProfiles("h2db")
annotation class SpringMvcDbTest