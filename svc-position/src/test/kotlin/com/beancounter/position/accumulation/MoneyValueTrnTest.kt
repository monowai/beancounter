package com.beancounter.position.accumulation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.AssetUtils.Companion.getTestAsset
import com.beancounter.common.utils.BcJson.Companion.objectMapper
import com.beancounter.common.utils.DateUtils
import com.beancounter.position.Constants.Companion.NASDAQ
import com.beancounter.position.Constants.Companion.fourK
import com.beancounter.position.Constants.Companion.hundred
import com.beancounter.position.Constants.Companion.ten
import com.beancounter.position.Constants.Companion.twoK
import com.beancounter.position.hasAmount
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import java.math.BigDecimal

/**
 * Tests the lifecycle of a transaction over all supported transaction types and verifies
 * key values in the various currency buckets.
 *
 * Simple FX values make assertions easier to calculate.
 */
@SpringBootTest(classes = [Accumulator::class])
internal class MoneyValueTrnTest {
    private val microsoft =
        getTestAsset(
            NASDAQ,
            "MSFT"
        )

    private val tradePortfolioRate = BigDecimal("1.724")

    private val dateUtils = DateUtils()
    private val buyBehaviour = BuyBehaviour()
    private val dividendBehaviour = DividendBehaviour()
    private val pPurchases = "purchases"
    private val pCostBasis = "costBasis"
    private val pDividends = "dividends"
    private val sellBehaviour = SellBehaviour()
    private val splitBehaviour = SplitBehaviour()

    /**
     * Tests the lifecycle of a transaction over all supported transaction types and verifies
     * key values in the various currency buckets.
     *
     * Simple FX values make assertions easier to calculate.
     */
    @Test
    fun `should value transactions in tracked currencies`() {
        val positions = Positions()
        val position = positions.getOrCreate(microsoft)
        buyBehaviour.accumulate(
            buyTrn(),
            positions
        )
        assertThat(position.quantityValues.getTotal())
            .isEqualTo(hundred)
        assertThat(position.getMoneyValues(Position.In.TRADE))
            .hasAmount(
                pPurchases,
                twoK
            ).hasAmount(
                pCostBasis,
                twoK
            )
        assertThat(position.getMoneyValues(Position.In.BASE))
            .hasAmount(
                pPurchases,
                twoK
            ).hasAmount(
                pCostBasis,
                twoK
            )

        val amount = BigDecimal("3448.00")
        assertThat(position.getMoneyValues(Position.In.PORTFOLIO))
            .hasAmount(
                pPurchases,
                amount
            ).hasAmount(
                pCostBasis,
                amount
            )
        dividendBehaviour.accumulate(
            dividendTrn(),
            positions
        )
        assertThat(position.quantityValues.getTotal())
            .isEqualTo(hundred)
        assertThat(position.getMoneyValues(Position.In.TRADE)).hasAmount(
            pDividends,
            ten
        )
        assertThat(position.getMoneyValues(Position.In.BASE)).hasAmount(
            pDividends,
            ten
        )
        assertThat(position.getMoneyValues(Position.In.PORTFOLIO))
            .hasAmount(
                pDividends,
                BigDecimal("17.24")
            )
        assertThat(position.dateValues.lastDividend).isNotNull
        assertThat(
            dateUtils.isToday(position.dateValues.lastDividend!!.toString())
        )
        splitBehaviour.accumulate(
            splitTrn(),
            positions
        )

        val deepCopy =
            objectMapper.readValue(
                objectMapper.writeValueAsBytes(position),
                Position::class.java
            )
        assertThat(position.getMoneyValues(Position.In.TRADE).costBasis)
            .isEqualByComparingTo(deepCopy.getMoneyValues(Position.In.TRADE).costBasis)
        assertThat(position.getMoneyValues(Position.In.BASE).costBasis)
            .isEqualByComparingTo(deepCopy.getMoneyValues(Position.In.BASE).costBasis)
        assertThat(position.getMoneyValues(Position.In.PORTFOLIO).costBasis)
            .isEqualByComparingTo(deepCopy.getMoneyValues(Position.In.PORTFOLIO).costBasis)
        sellBehaviour.accumulate(
            sellTrn(position),
            positions
        )
        validatePosition(
            position,
            amount
        )
    }

    private fun buyTrn() =
        Trn(
            trnType = TrnType.BUY,
            asset = microsoft,
            quantity = hundred,
            tradeAmount = twoK,
            tradeCashRate = BigDecimal("0.56"),
            tradePortfolioRate = tradePortfolioRate
        )

    private fun dividendTrn() =
        Trn(
            trnType = TrnType.DIVI,
            asset = microsoft,
            quantity = BigDecimal.ZERO,
            tradeAmount = BigDecimal.TEN,
            tradeCashRate = BigDecimal.TEN,
            tradePortfolioRate = tradePortfolioRate,
            cashAmount = BigDecimal.TEN
        )

    private fun sellTrn(position: Position) =
        Trn(
            trnType = TrnType.SELL,
            asset = microsoft,
            quantity = position.quantityValues.getTotal(),
            tradeAmount = fourK,
            tradeCashRate = BigDecimal.TEN,
            tradePortfolioRate = tradePortfolioRate
        )

    private fun splitTrn() =
        Trn(
            trnType = TrnType.SPLIT,
            asset = microsoft,
            quantity = BigDecimal.TEN,
            tradeCashRate = BigDecimal.TEN,
            tradePortfolioRate = tradePortfolioRate,
            cashAmount = BigDecimal.TEN
        )

    private fun validatePosition(
        position: Position,
        amount: BigDecimal
    ) {
        assertThat(position.getMoneyValues(Position.In.TRADE).sales)
            .isEqualByComparingTo(fourK)
        assertThat(position.getMoneyValues(Position.In.TRADE).realisedGain)
            .isEqualByComparingTo(twoK)
        assertThat(position.getMoneyValues(Position.In.BASE).sales)
            .isEqualByComparingTo(fourK)
        assertThat(position.getMoneyValues(Position.In.BASE).realisedGain)
            .isEqualByComparingTo(twoK)
        assertThat(position.getMoneyValues(Position.In.PORTFOLIO).sales)
            .isEqualByComparingTo(BigDecimal("6896.00"))
        assertThat(position.getMoneyValues(Position.In.PORTFOLIO).realisedGain)
            .isEqualByComparingTo(amount)
    }
}