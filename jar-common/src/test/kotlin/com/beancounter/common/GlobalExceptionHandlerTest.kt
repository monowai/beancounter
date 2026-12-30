package com.beancounter.common

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.GlobalExceptionHandler
import com.beancounter.common.exception.SystemException
import jakarta.servlet.http.HttpServletRequest
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.exception.ConstraintViolationException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import java.sql.SQLException

/**
 * Assert SpringException details as returned by the MVC GlobalExceptionHandler.
 */
class GlobalExceptionHandlerTest {
    private val request: HttpServletRequest = mock(HttpServletRequest::class.java)
    private val uri = "/mocked/error"
    private val geh = GlobalExceptionHandler()

    @BeforeEach
    fun mockDefaults() {
        `when`(request.requestURI).thenReturn(uri)
    }

    private val message = "detail"

    @Test
    fun is_BadRequest() {
        assertThat(geh.handleBadRequest())
            .isNotNull
            .hasFieldOrPropertyWithValue(
                message,
                "We are unable to process your request."
            )
    }

    @Test
    fun is_SystemException() {
        val se = SystemException("SE")
        assertThat(
            geh.handleSystemException(
                se
            )
        ).isNotNull
            .hasFieldOrPropertyWithValue(
                message,
                GlobalExceptionHandler.UNEXPECTED
            )
    }

    @Test
    fun is_BusinessException() {
        val be = BusinessException("BE")
        assertThat(
            geh.handleBusinessException(
                be
            )
        ).isNotNull
            .hasFieldOrPropertyWithValue(
                message,
                be.message
            )
    }

    @Test
    fun is_DataIntegrityException() {
        assertThat(
            geh.handleIntegrity(
                DataIntegrityViolationException("DE")
            )
        ).isNotNull
            .hasFieldOrPropertyWithValue(
                message,
                GlobalExceptionHandler.CONFLICTS
            )
    }

    @Test
    fun `should log which constraint refused a change and not the row it refused`() {
        val logger = LoggerFactory.getLogger(GlobalExceptionHandler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val sql = SQLException("Detail: Key (email)=(someone@test.com) already exists.", "23505")

        try {
            geh.handleIntegrity(
                DataIntegrityViolationException(
                    "could not execute statement",
                    ConstraintViolationException("could not execute statement", sql, "uk_user_email")
                )
            )
        } finally {
            logger.detachAppender(appender)
        }

        assertThat(appender.list).singleElement().satisfies({
            assertThat(it.formattedMessage)
                .contains("uk_user_email", "23505", SQLException::class.java.name)
                .doesNotContain("someone@test.com")
            assertThat(it.throwableProxy).isNull()
        })
    }
}