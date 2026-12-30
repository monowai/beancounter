package com.beancounter.position.valuation

import com.beancounter.common.model.Position
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import kotlin.reflect.full.memberProperties

/**
 * Guards PortfolioConsolidation against silently dropping Position
 * state in the aggregated (multi-portfolio) view.
 *
 * It rebuilds the aggregate Position field by field, so every
 * property added to Position must be consciously classified here: either it
 * is merged, or it is explicitly excluded with a reason. A new field that is
 * neither fails this test — which is exactly the bug that shipped when
 * `held` (per-broker quantities) was added to Position but never merged,
 * leaving the aggregated sell dialog without broker holdings.
 */
class MergePositionsCompletenessTest {
    // Properties it carries into the aggregate.
    private val merged =
        setOf(
            "quantityValues", // summed
            "moneyValues", // summed per bucket
            "periodicCashFlows", // the TRADE view of cashFlowsByCurrency
            "cashFlowsByCurrency", // added up per currency
            "held", // per-broker quantities, summed by broker name
            "subAccounts", // per-sub-account balances, summed by code
            "dateValues", // adoptDates
            "deals", // each portfolio's, one after the other
            "splits", // each once, however many portfolios recorded it
            "earmarkedQuantity" // signed net PROPOSED cash-leg qty, summed
        )

    // Properties intentionally not merged.
    private val excluded =
        setOf(
            "moneyMovedOn", // read while a portfolio's own trns accumulate, done by then
            "hasUnstatedPast", // likewise
            "wasStated", // likewise
            "isChangeUnpriced", // derived by the valuation that follows
            "isChangeLeftOut", // likewise
            "isDealtOnDay", // likewise
            "restatedOnDay", // derived by the valuation that follows, from deals
            "soldOutSpans", // read by adoptDates to find when the holdings together opened
            "heldFrom", // likewise
            "isHeld", // read off quantityValues and portfolioBreakdown
            "asset", // aggregate identity — positions are keyed by it
            "portfolioBreakdown" // derived AFTER merge by applyPortfolioBreakdown
        )

    @Test
    fun `every Position property is either merged or explicitly excluded`() {
        val properties = Position::class.memberProperties.map { it.name }.toSet()

        assertThat(merged.intersect(excluded)).isEmpty()
        assertThat(merged + excluded)
            .withFailMessage(
                "Position properties changed. For each new property, either merge it in " +
                    "PortfolioConsolidation and add it to `merged`, or justify it in " +
                    "`excluded`. Unclassified: %s — stale entries: %s",
                properties - merged - excluded,
                (merged + excluded) - properties
            ).containsExactlyInAnyOrderElementsOf(properties)
    }
}