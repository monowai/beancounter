package com.beancounter.position.valuation

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.beancounter.common.model.Asset
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.US
import com.beancounter.position.irr.valued
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.ArgumentMatchers
import org.mockito.Mock
import org.mockito.Mockito.lenient
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.messaging.Message
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Test suite for MarketValueUpdateProducer to ensure proper message publishing via Spring Cloud Stream.
 *
 * This class tests:
 * - Portfolio message publishing via StreamBridge
 * - StreamBridge interaction
 * - Message payload handling
 *
 * Tests verify that the MarketValueUpdateProducer correctly
 * publishes portfolio updates via the configured binding.
 */
@ExtendWith(MockitoExtension::class)
class MarketValueUpdateProducerTest {
    @Mock
    private lateinit var streamBridge: StreamBridge

    private lateinit var marketValueUpdateProducer: MarketValueUpdateProducer

    private lateinit var testPortfolio: Portfolio

    @BeforeEach
    fun setUp() {
        testPortfolio = TestHelpers.createTestPortfolio("test-portfolio")
        marketValueUpdateProducer = MarketValueUpdateProducer(streamBridge, DateUtils())
        lenient().`when`(streamBridge.send(any(), any<Message<*>>())).thenReturn(true)
    }

    @Test
    fun `should send portfolio message via StreamBridge`() {
        // When
        marketValueUpdateProducer.sendMessage(testPortfolio)

        // Then
        verify(streamBridge).send(
            eq("portfolioMarketValue-out-0"),
            ArgumentMatchers.argThat<Message<Portfolio>> { message ->
                message.payload == testPortfolio
            }
        )
    }

    @Test
    fun `should handle different portfolio types`() {
        // Given
        val differentPortfolio = TestHelpers.createTestPortfolio("different-portfolio", "EUR")

        // When
        marketValueUpdateProducer.sendMessage(differentPortfolio)

        // Then
        verify(streamBridge).send(
            eq("portfolioMarketValue-out-0"),
            ArgumentMatchers.argThat<Message<Portfolio>> { message ->
                message.payload == differentPortfolio
            }
        )
    }

    @Test
    fun `should name the holding without a price that a value leaves out, unless nothing else is known`() {
        val positions = Positions(testPortfolio)
        val leftOut = LeftOut.of(TestHelpers.createTestAsset("NO_PRICE", "US"), LeftOut.Reason.NO_PRICE)
        val total = Totals(testPortfolio.base, marketValue = null, leftOut = listOf(leftOut))
        positions.setTotal(Position.In.BASE, total)

        marketValueUpdateProducer.publish(positions)
        verify(streamBridge, never()).send(any(), any<Message<*>>())

        positions.setTotal(Position.In.BASE, total.copy(marketValue = BigDecimal.TEN))
        marketValueUpdateProducer.publish(positions)
        verify(streamBridge).send(
            eq("portfolioMarketValue-out-0"),
            ArgumentMatchers.argThat<Message<Portfolio>> {
                it.payload.marketValue.compareTo(BigDecimal.TEN) == 0 && it.payload.leftOut == listOf(leftOut)
            }
        )
    }

    @Test
    fun `should send a value that counts a holding whose cost is not known`() {
        val positions = Positions(testPortfolio)
        val leftOut = LeftOut.of(TestHelpers.createTestAsset("NO_COST", "US"), LeftOut.Reason.NO_COST)
        val total = Totals(testPortfolio.base, marketValue = BigDecimal.TEN, leftOut = listOf(leftOut))
        positions.setTotal(Position.In.BASE, total)

        marketValueUpdateProducer.publish(positions)

        verify(streamBridge).send(
            eq("portfolioMarketValue-out-0"),
            ArgumentMatchers.argThat<Message<Portfolio>> { it.payload.marketValue.compareTo(BigDecimal.TEN) == 0 }
        )
    }

    @Test
    fun `should send what the priced holdings are worth when another has no price`() {
        val priced = TestHelpers.createTestAsset("PRICED", US.code)
        val unpriced = TestHelpers.createTestAsset("NO_PRICE", US.code)
        val bought = LocalDate.of(2024, 1, 2)
        val alone = valued(testPortfolio, listOf(buy(priced, bought)), mapOf(priced to "12"))
        val both = valued(testPortfolio, listOf(buy(priced, bought), buy(unpriced, bought)), mapOf(priced to "12"))

        val sent = published(both)

        assertThat(sent?.marketValue).isEqualByComparingTo("1200")
        assertThat(sent?.irr).isEqualTo(published(alone)?.irr).isGreaterThan(BigDecimal.ZERO)
        assertThat(sent?.gainOnDay).isEqualTo(published(alone)?.gainOnDay)
        assertThat(sent?.assetClassification?.values?.single()).isEqualByComparingTo("1200")
    }

    @Test
    fun `should not send a value of nothing when no holding has a price`() {
        val unpriced = TestHelpers.createTestAsset("NO_PRICE", US.code)

        val valued = valued(testPortfolio, listOf(buy(unpriced, LocalDate.of(2024, 1, 2))), emptyMap())

        assertThat(published(valued)).isNull()
    }

    private fun buy(
        asset: Asset,
        date: LocalDate
    ) = Trn(
        asset = asset,
        trnType = TrnType.BUY,
        quantity = BigDecimal("100"),
        tradeDate = date,
        tradeAmount = BigDecimal("1000"),
        cashAmount = BigDecimal("-1000"),
        portfolio = testPortfolio
    )

    /** What [positions], valued today, send; null when nothing. */
    private fun published(positions: Positions): Portfolio? {
        clearInvocations(streamBridge)
        marketValueUpdateProducer.publish(positions.apply { asAt = DateUtils.TODAY })
        return mockingDetails(streamBridge)
            .invocations
            .map { (it.arguments[1] as Message<*>).payload as Portfolio }
            .singleOrNull()
    }

    @Test
    fun `should send a return bc-data has no room for as unknown, not lose the update`() {
        val positions = Positions(testPortfolio)
        positions.setTotal(Position.In.BASE, Totals(testPortfolio.base, irr = BigDecimal("2.1E+12")))

        marketValueUpdateProducer.publish(positions)

        verify(streamBridge).send(
            eq("portfolioMarketValue-out-0"),
            ArgumentMatchers.argThat<Message<Portfolio>> { it.payload.irr == null }
        )
    }

    @Test
    fun `a payload that cannot be built is logged and does not fail the valuation`() {
        val dateUtils: DateUtils = mock()
        whenever(dateUtils.isToday(any())).thenReturn(true)
        whenever(dateUtils.getDate(any<String>())).thenThrow(IllegalArgumentException("bad asAt"))
        val producer = MarketValueUpdateProducer(streamBridge, dateUtils)
        val positions = Positions(testPortfolio)

        val logger = LoggerFactory.getLogger(MarketValueUpdateProducer::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val thrown =
            try {
                catchThrowable { producer.publish(positions) }
            } finally {
                logger.detachAppender(appender)
            }

        assertThat(thrown).isNull()
        verify(streamBridge, never()).send(any(), any<Message<*>>())
        assertThat(appender.list).anySatisfy {
            assertThat(it.level).isEqualTo(Level.ERROR)
            assertThat(it.formattedMessage).contains(testPortfolio.code)
        }
    }
}