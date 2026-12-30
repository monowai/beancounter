package com.beancounter.position.valuation

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.LeftOut
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Totals
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson
import com.beancounter.position.Constants.Companion.NZD
import com.beancounter.position.Constants.Companion.USD
import com.beancounter.position.irr.VALUED_ON
import com.beancounter.position.irr.valued
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** A group of holdings comes to what the total of a portfolio with nothing else in it does. */
class GroupTotalsTest {
    private val portfolio = Portfolio("P", currency = USD, base = USD)
    private val shares =
        Asset(code = "SHARES", id = "SHARES", name = "Shares", market = Market("US", currencyId = USD.code))
    private val others =
        Asset(code = "OTHERS", id = "OTHERS", name = "Others", market = Market("US", currencyId = USD.code))
    private val local =
        Asset(code = "LOCAL", id = "LOCAL", name = "Local", market = Market("NZX", currencyId = NZD.code))
    private val pension =
        Asset(
            code = "PENSION",
            id = "PENSION",
            name = "Pension",
            market = Market("PRIVATE", currencyId = USD.code),
            category = AssetCategory.POLICY,
            assetCategory = AssetCategory(AssetCategory.POLICY, "Policy")
        )
    private val bought = VALUED_ON.minusYears(1)

    private fun trn(
        asset: Asset,
        type: TrnType,
        amount: String,
        date: LocalDate = bought,
        units: String = "10"
    ) = Trn(
        trnType = type,
        asset = asset,
        quantity = BigDecimal(units),
        tradeAmount = BigDecimal(amount),
        tradeDate = date,
        tradeCurrency = Positions.getTradeCurrency(asset),
        tradeBaseRate = if (asset === local) BigDecimal("0.5") else BigDecimal.ONE,
        tradePortfolioRate = if (asset === local) BigDecimal("0.5") else BigDecimal.ONE,
        portfolio = portfolio
    )

    private fun valuedWith(
        vararg trns: Trn,
        prices: Map<Asset, String>
    ) = valued(
        portfolio,
        trns.toList(),
        prices,
        mapOf((NZD to USD) to "0.5")
    )

    private fun Positions.byMarket(
        market: String,
        view: Position.In = Position.In.PORTFOLIO
    ) = groupTotals
        .getValue(GroupByPreference.MARKET)
        .getValue(market)
        .all
        .getValue(view)

    private fun Positions.total(view: Position.In = Position.In.PORTFOLIO): Totals = totals.getValue(view)

    @Test
    fun `should total a group as a portfolio of it alone, but for its share of the whole`() {
        val ours = arrayOf(trn(shares, TrnType.BUY, "1000"), trn(others, TrnType.BUY, "500"))
        val prices = mapOf(shares to "120", others to "40")
        val together =
            valuedWith(*ours, trn(local, TrnType.BUY, "800"), prices = prices + (local to "120"))

        val group = together.byMarket("US")

        assertThat(group.copy(weight = null)).isEqualTo(valuedWith(*ours, prices = prices).total().copy(weight = null))
        assertThat(group.marketValue).isEqualByComparingTo("1600")
        assertThat(group.costValue).isEqualByComparingTo("1500")
        assertThat(group.unrealisedGain).isEqualByComparingTo("100")
        assertThat(group.weight).isEqualByComparingTo("0.727273")
        assertThat(group.irr).isNotNull()
    }

    @Test
    fun `should name in each group what that group leaves out`() {
        val valued =
            valuedWith(
                trn(shares, TrnType.BUY, "1000"),
                trn(others, TrnType.BUY, "500"),
                trn(local, TrnType.BUY, "800"),
                prices = mapOf(shares to "120", local to "100")
            )

        assertThat(valued.byMarket("US").leftOut).containsExactly(LeftOut.of(others, LeftOut.Reason.NO_PRICE))
        assertThat(valued.byMarket("US").marketValue).isEqualByComparingTo("1200")
        assertThat(valued.byMarket("US").costValue).isEqualByComparingTo("1000")
        assertThat(valued.byMarket("NZX").leftOut).isEmpty()
    }

    @Test
    fun `should total what a group still holds apart when some of it was sold`() {
        val sold = trn(others, TrnType.SELL, "700", bought.plusMonths(1))
        val valued =
            valuedWith(
                trn(shares, TrnType.BUY, "1000"),
                trn(others, TrnType.BUY, "500"),
                sold,
                trn(local, TrnType.BUY, "800"),
                prices = mapOf(shares to "120", local to "100")
            )

        val group = valued.groupTotals.getValue(GroupByPreference.MARKET).getValue("US")

        assertThat(group.all.getValue(Position.In.PORTFOLIO).realisedGain).isEqualByComparingTo("200")
        val held = checkNotNull(group.held).getValue(Position.In.PORTFOLIO)
        assertThat(held.realisedGain).isEqualByComparingTo("0")
        assertThat(held.gain).isEqualByComparingTo("200")
        assertThat(
            valued.groupTotals
                .getValue(GroupByPreference.MARKET)
                .getValue("NZX")
                .held
        ).isNull()
    }

    @Test
    fun `should total what a group holds that can be traded apart from its property`() {
        val home =
            Asset(
                code = "HOME",
                id = "HOME",
                name = "Home",
                market = Market("US", currencyId = USD.code),
                category = AssetCategory.RE,
                assetCategory = AssetCategory(AssetCategory.RE, "Property")
            )
        val bought = trn(shares, TrnType.BUY, "1000")
        val prices = mapOf(shares to "120", home to "900")

        val mixed = valuedWith(bought, trn(home, TrnType.BUY, "5000"), prices = prices)
        val group = mixed.groupTotals.getValue(GroupByPreference.MARKET).getValue("US")

        assertThat(group.held).isNull()
        assertThat(checkNotNull(group.traded).getValue(Position.In.PORTFOLIO).marketValue).isEqualByComparingTo("1200")
        val alone = valuedWith(bought, prices = prices - home)
        assertThat(
            alone.groupTotals
                .getValue(GroupByPreference.MARKET)
                .getValue("US")
                .traded
        ).isNull()
    }

    @Test
    fun `should total trade values of several currencies in the base currency`() {
        val valued =
            valuedWith(
                trn(shares, TrnType.BUY, "1000"),
                trn(local, TrnType.BUY, "800"),
                prices = mapOf(shares to "120", local to "100")
            )

        assertThat(valued.byMarket("NZX", Position.In.TRADE)).isEqualTo(valued.byMarket("NZX", Position.In.BASE))
        assertThat(valued.byMarket("NZX", Position.In.TRADE).currency).isEqualTo(USD)
    }

    @Test
    fun `should give the cost and gains of the whole beside those of its groups`() {
        val total =
            valuedWith(
                trn(shares, TrnType.BUY, "1000"),
                trn(shares, TrnType.SELL, "600", bought.plusMonths(1), units = "5"),
                prices = mapOf(shares to "120")
            ).total()

        assertThat(total.costValue).isEqualByComparingTo("500")
        assertThat(total.realisedGain).isEqualByComparingTo("100")
        assertThat(total.unrealisedGain).isEqualByComparingTo("100")
        assertThat(total.weight).isEqualByComparingTo("1")
    }

    @Test
    fun `should give the change of a holding on the day as a share, unless its balance was stated again`() {
        val valued =
            valuedWith(
                trn(shares, TrnType.BUY, "1000"),
                trn(pension, TrnType.BALANCE, "100", units = "100"),
                trn(pension, TrnType.BALANCE, "200", VALUED_ON, units = "200"),
                prices = mapOf(shares to "120", pension to "1")
            )
        val percentOf = { asset: Asset ->
            valued.getOrThrow(asset).getMoneyValues(Position.In.PORTFOLIO).changeOnDayPercent
        }

        assertThat(percentOf(shares)).isNotNull()
        assertThat(percentOf(pension)).isNull()
    }

    @Test
    fun `should not know the change of a holding as a share when its price is too old to know it as an amount`() {
        val moneyOf = { daysOld: Long ->
            valued(
                portfolio,
                listOf(trn(shares, TrnType.BUY, "1000")),
                mapOf(shares to "120"),
                pricedOn = VALUED_ON.minusDays(daysOld)
            ).getOrThrow(shares).getMoneyValues(Position.In.PORTFOLIO)
        }

        assertThat(moneyOf(1).gainOnDay).isNotNull()
        assertThat(moneyOf(1).changeOnDayPercent).isNotNull()
        assertThat(moneyOf(11).gainOnDay).isNull()
        assertThat(moneyOf(11).changeOnDayPercent).isNull()
    }

    @Test
    fun `should send and read the totals of groups`() {
        val valued = valuedWith(trn(shares, TrnType.BUY, "1000"), prices = mapOf(shares to "120"))
        val json = BcJson.objectMapper.writeValueAsString(valued)

        val read = BcJson.objectMapper.readValue(json, Positions::class.java)

        assertThat(read.byMarket("US").marketValue).isEqualByComparingTo("1200")
    }
}