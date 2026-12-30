package com.beancounter.marketdata.trn

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.PortfolioInput
import com.beancounter.common.model.Broker
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.Constants.Companion.NASDAQ
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetService
import com.beancounter.marketdata.broker.BrokerRepository
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.trn.broker.TrnBrokerService
import com.beancounter.marketdata.trn.broker.TrnBrokerService.Companion.NO_BROKER
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.InstanceOfAssertFactories.BIG_DECIMAL
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Broker-scoped holdings must apply corporate-action SPLIT transactions even though
 * those rows carry no broker (broker_id is null). Otherwise a position that was sold
 * out at the broker reads negative: the split that grew the holding is silently dropped.
 *
 * Repro (real incident): VO at DBS — BUY 12, a 4:1 SPLIT (no broker), SELL of the
 * post-split shares. Without the split the broker view computes BUY - SELL and goes
 * negative.
 */
@SpringMvcDbTest
class BrokerHoldingsSplitTest {
    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Autowired
    private lateinit var trnBrokerService: TrnBrokerService

    @Autowired
    private lateinit var brokerRepository: BrokerRepository

    @Autowired
    private lateinit var portfolioService: PortfolioService

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var trnRepository: TrnRepository

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var systemUserService: Registration

    private fun seedSplitScenario(
        user: SystemUser,
        brokerName: String,
        portfolioCode: String,
        assetCode: String,
        sellQty: String,
        splitBroker: String? = null
    ): Broker {
        val broker = brokerRepository.save(Broker(name = brokerName, owner = user))
        val splitAt = splitBroker?.let { if (it == brokerName) broker else brokerRepository.save(Broker(it, it, user)) }
        val portfolio =
            portfolioService
                .save(
                    listOf(
                        PortfolioInput(
                            code = portfolioCode,
                            name = portfolioCode,
                            currency = USD.code
                        )
                    )
                ).first()
        val asset =
            assetService
                .handle(
                    AssetRequest(
                        AssetInput(NASDAQ.code, assetCode),
                        assetCode
                    )
                ).data[assetCode]!!

        // BUY 12 at the broker
        trnRepository.save(
            Trn(
                trnType = TrnType.BUY,
                asset = asset,
                quantity = BigDecimal("12"),
                portfolio = portfolio,
                broker = broker,
                tradeDate = LocalDate.of(2026, 1, 1)
            )
        )
        // 4:1 SPLIT, a corporate action: usually it carries no broker
        trnRepository.save(
            Trn(
                trnType = TrnType.SPLIT,
                asset = asset,
                quantity = BigDecimal("4"),
                portfolio = portfolio,
                broker = splitAt,
                tradeDate = LocalDate.of(2026, 4, 21)
            )
        )
        // SELL post-split shares at the broker
        trnRepository.save(
            Trn(
                trnType = TrnType.SELL,
                asset = asset,
                quantity = BigDecimal(sellQty),
                portfolio = portfolio,
                broker = broker,
                tradeDate = LocalDate.of(2026, 6, 23)
            )
        )
        return broker
    }

    @Test
    fun `broker holdings apply broker-null split so position is not negative`() {
        val user = SystemUser(id = "broker-split-user", email = "broker-split@test.com")
        mockAuthConfig.login(user, systemUserService)

        // 12 shares, 4:1 split -> 48, sell 40 -> net 8 (not 12 - 40 = -28)
        val broker = seedSplitScenario(user, "DBS", "BSPLIT-P1", "BSPL", sellQty = "40")

        val holdings = trnBrokerService.getBrokerHoldings(broker.id)

        val position = holdings.holdings.firstOrNull { it.assetCode == "BSPL" }
        assertThat(position)
            .describedAs("split-adjusted position must be present and positive")
            .isNotNull
        assertThat(position!!.quantity).isEqualByComparingTo("8")
    }

    @Test
    fun `broker holdings apply same-day split before same-day sell`() {
        val user = SystemUser(id = "broker-split-sameday", email = "broker-split-sameday@test.com")
        mockAuthConfig.login(user, systemUserService)

        val broker = brokerRepository.save(Broker(name = "DBS", owner = user))
        val portfolio =
            portfolioService
                .save(listOf(PortfolioInput(code = "BSPLIT-SD", name = "BSPLIT-SD", currency = USD.code)))
                .first()
        val asset =
            assetService
                .handle(AssetRequest(AssetInput(NASDAQ.code, "BSPLSD"), "BSPLSD"))
                .data["BSPLSD"]!!

        val sameDay = LocalDate.of(2026, 4, 21)
        // Bought the day before; 4:1 SPLIT and SELL on the same date — the sale is in new shares.
        trnRepository.save(
            Trn(
                trnType = TrnType.BUY,
                asset = asset,
                quantity = BigDecimal("12"),
                portfolio = portfolio,
                broker = broker,
                tradeDate = sameDay.minusDays(1)
            )
        )
        trnRepository.save(
            Trn(
                trnType = TrnType.SPLIT,
                asset = asset,
                quantity = BigDecimal("4"),
                portfolio = portfolio,
                broker = null,
                tradeDate = sameDay
            )
        )
        trnRepository.save(
            Trn(
                trnType = TrnType.SELL,
                asset = asset,
                quantity = BigDecimal("40"),
                portfolio = portfolio,
                broker = broker,
                tradeDate = sameDay
            )
        )

        val holdings = trnBrokerService.getBrokerHoldings(broker.id)

        // 12 -> *4 = 48, sell 40 -> 8. A pre-split sell would yield (12-40)*4 = -112.
        val position = holdings.holdings.firstOrNull { it.assetCode == "BSPLSD" }
        assertThat(position).isNotNull
        assertThat(position!!.quantity).isEqualByComparingTo("8")
    }

    @Test
    fun `findForBroker includes broker-null split for downstream accumulation`() {
        val user = SystemUser(id = "broker-split-pos-user", email = "broker-split-pos@test.com")
        mockAuthConfig.login(user, systemUserService)

        val broker = seedSplitScenario(user, "IBKR", "BSPLIT-P2", "BSPL", sellQty = "48")

        val trns = trnBrokerService.findForBroker(broker.id, LocalDate.of(2026, 6, 23))

        assertThat(trns.map { it.trnType })
            .describedAs("split must be returned so the Accumulator can apply it")
            .contains(TrnType.SPLIT)
    }

    @ParameterizedTest
    @ValueSource(strings = ["DBS", "IBKR"])
    fun `a split recorded at any broker applies once at each that holds the asset`(splitBroker: String) {
        val user = SystemUser(id = "split-at-$splitBroker", email = "split-at-$splitBroker@test.com")
        mockAuthConfig.login(user, systemUserService)
        val broker = seedSplitScenario(user, "DBS", "BSPLIT-$splitBroker", "BSPL", sellQty = "40", splitBroker)

        assertThat(trnBrokerService.getBrokerHoldings(broker.id).holdings.map { it.quantity })
            .singleElement(BIG_DECIMAL)
            .isEqualByComparingTo("8")
        assertThat(trnBrokerService.findForBroker(broker.id, LocalDate.of(2026, 6, 23)).map { it.trnType })
            .containsExactlyInAnyOrder(TrnType.BUY, TrnType.SPLIT, TrnType.SELL)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a trade dated after today is not held yet`(isAtBroker: Boolean) {
        val user = SystemUser(id = "later-$isAtBroker", email = "later-$isAtBroker@test.com")
        mockAuthConfig.login(user, systemUserService)
        val broker = seedSplitScenario(user, "DBS", "LATER-$isAtBroker", "BSPL", sellQty = "40")
        val trades = trnRepository.findAllByBrokerId(broker.id, user)
        val sale = trades.single { it.trnType == TrnType.SELL }
        sale.tradeDate = LocalDate.now().plusDays(2)
        trades.forEach {
            if (!isAtBroker) it.broker = null
            trnRepository.save(it)
        }
        val brokerId = if (isAtBroker) broker.id else NO_BROKER

        assertThat(trnBrokerService.getBrokerHoldings(brokerId).holdings.map { it.quantity })
            .singleElement(BIG_DECIMAL)
            .isEqualByComparingTo("48")
        assertThat(trnBrokerService.getAssetBrokerHoldings(sale.asset.id).data.map { it.holding.quantity })
            .singleElement(BIG_DECIMAL)
            .isEqualByComparingTo("48")
    }

    @Test
    fun `a split of what the broker is still to buy is not among its transactions`() {
        val user = SystemUser(id = "split-to-buy", email = "split-to-buy@test.com")
        mockAuthConfig.login(user, systemUserService)
        val broker = seedSplitScenario(user, "DBS", "BSPLIT-TB", "BSPL", sellQty = "40")
        trnRepository.findAllByBrokerId(broker.id, user).filter { it.trnType != TrnType.SPLIT }.forEach {
            it.tradeDate = LocalDate.now().plusDays(2)
            trnRepository.save(it)
        }

        assertThat(trnBrokerService.settledTrns(broker.id)).isEmpty()
        assertThat(trnBrokerService.findForBroker(broker.id, LocalDate.now())).isEmpty()
    }

    @Test
    fun `a split applies to units held at no broker`() {
        val user = SystemUser(id = "split-no-broker", email = "split-no-broker@test.com")
        mockAuthConfig.login(user, systemUserService)
        val broker = seedSplitScenario(user, "DBS", "BSPLIT-NB", "BSPL", sellQty = "40", splitBroker = "DBS")
        trnRepository.findAllByBrokerId(broker.id, user).filter { it.trnType != TrnType.SPLIT }.forEach {
            it.broker = null
            trnRepository.save(it)
        }

        assertThat(trnBrokerService.getBrokerHoldings(NO_BROKER).holdings.map { it.quantity })
            .singleElement(BIG_DECIMAL)
            .isEqualByComparingTo("8")
        assertThat(trnBrokerService.findForBroker(NO_BROKER, LocalDate.of(2026, 6, 23)).map { it.trnType })
            .containsExactlyInAnyOrder(TrnType.BUY, TrnType.SPLIT, TrnType.SELL)
    }
}