package com.beancounter.common.model

import com.beancounter.common.utils.BcJson
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Parts are an asset code, what it is worth and what it cost. */
class KnownPartTest {
    private class Part(
        val code: String,
        val worth: String?,
        val cost: String?,
        val isHeld: Boolean = true
    )

    private val beta = Part("BETA", "96380", "90000")
    private val acme = Part("ACME", null, "5000")

    private fun leftOut(code: String) = LeftOut(code, code, null, LeftOut.Reason.NO_PRICE)

    private fun part(vararg parts: Part) =
        KnownPart(parts.toList(), { it.worth?.toBigDecimal() }, { leftOut(it.code) }, { it.isHeld })

    private fun KnownPart<Part>.cost(): BigDecimal? = sum { it.cost?.toBigDecimal() }

    @Test
    fun `should leave a part without a value out of every sum, and name it`() {
        val known = part(beta, acme)

        assertThat(known.total).isEqualByComparingTo("96380")
        assertThat(known.cost()).isEqualByComparingTo("90000")
        assertThat(known.leftOut).containsExactly(leftOut("ACME"))
    }

    @Test
    fun `should name an asset once`() {
        assertThat(part(acme, beta, acme).leftOut).containsExactly(leftOut("ACME"))
    }

    @Test
    fun `should give of several reasons for an asset the one that leaves out the most`() {
        val reasons = { given: List<LeftOut.Reason> ->
            given.map { leftOut("ACME").copy(reason = it, figures = it.figures) }.merged().map { it.reason }
        }

        with(LeftOut.Reason.NO_CHANGE) {
            assertThat(reasons(listOf(this, LeftOut.Reason.NO_COST))).containsExactly(LeftOut.Reason.NO_COST)
            assertThat(reasons(listOf(this, LeftOut.Reason.NO_RATE))).containsExactly(LeftOut.Reason.NO_RATE)
        }
        assertThat(reasons(listOf(LeftOut.Reason.NOT_MEASURED, LeftOut.Reason.NO_COST)))
            .containsExactly(LeftOut.Reason.NO_COST)
    }

    @Test
    fun `should say every figure that an asset is left out of, for whichever reason`() {
        val named = leftOut("ACME")
        val withoutCost = named.copy(reason = LeftOut.Reason.NO_COST, figures = setOf(LeftOut.Figure.GAIN))
        val withoutChange = named.copy(reason = LeftOut.Reason.NO_CHANGE, figures = setOf(LeftOut.Figure.CHANGE))

        assertThat(listOf(withoutChange, withoutCost).merged())
            .containsExactly(withoutCost.copy(figures = setOf(LeftOut.Figure.GAIN, LeftOut.Figure.CHANGE)))
        assertThat(listOf(withoutCost, named).merged()).containsExactly(named)
    }

    @Test
    fun `should read an entry that was stored without its figures as its reason has them`() {
        val stored = """{"assetId":"A","code":"A","name":null,"reason":"NO_COST","debt":false}"""

        assertThat(BcJson.objectMapper.readValue(stored, LeftOut::class.java).figures)
            .containsExactly(LeftOut.Figure.GAIN)
    }

    @Test
    fun `should not know a sum when nothing in it is known`() {
        assertThat(listOf(part(acme).total, part(acme).cost())).containsOnlyNulls()
    }

    @Test
    fun `should not know only the sum that misses a figure of a part that counts`() {
        val known = part(beta, Part("GIFT", "100", null))

        assertThat(known.total).isEqualByComparingTo("96480")
        assertThat(known.cost()).isNull()
        assertThat(known.leftOut).isEmpty()
    }

    @Test
    fun `should not take what was sold for the value of what is held`() {
        val known = part(Part("SOLD", "0", "100", isHeld = false), acme)

        assertThat(known.total).isNull()
        assertThat(known.cost()).isEqualByComparingTo("100")
    }

    @Test
    fun `should come to nothing when there are no parts`() {
        assertThat(part().total).isEqualByComparingTo("0")
    }

    @Test
    fun `should send what a total leaves out`() {
        val total = Totals(Currency("USD"), leftOut = listOf(LeftOut("a1", "ACME", "Acme", LeftOut.Reason.NO_RATE)))

        val json = BcJson.objectMapper.valueToTree<tools.jackson.databind.JsonNode>(total)["leftOut"].toString()

        assertThat(json)
            .isEqualTo(
                """[{"assetId":"a1","code":"ACME","name":"Acme","reason":"NO_RATE","debt":false,"figures":["VALUE","GAIN","CHANGE"]}]"""
            )
    }
}