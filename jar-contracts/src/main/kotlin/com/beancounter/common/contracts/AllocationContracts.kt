package com.beancounter.common.contracts

import com.beancounter.common.model.LeftOut
import java.math.BigDecimal

/**
 * Asset allocation breakdown by category.
 * Used for retirement planning to determine actual portfolio allocation.
 * A holding whose value is not known is in none of the figures and is named in [leftOut]. A figure is null
 * when all that it would add up is left out.
 */
data class AllocationData(
    val cashAllocation: BigDecimal? = BigDecimal.ZERO,
    val equityAllocation: BigDecimal? = BigDecimal.ZERO,
    val housingAllocation: BigDecimal? = BigDecimal.ZERO,
    val totalValue: BigDecimal? = BigDecimal.ZERO,
    val currency: String = "USD",
    val categoryBreakdown: Map<String, CategoryAllocation> = emptyMap(),
    /**
     * Asset ids represented in the underlying portfolio positions. Lets
     * callers deduplicate against config-driven rollups (e.g. composite
     * pensions linked into a portfolio via a BALANCE trn) so a single
     * holding doesn't get counted twice in plan totals.
     */
    val heldAssetIds: Set<String> = emptySet(),
    /**
     * Sum of held CPF sub-account balances flagged liquid (OA / SA / RA
     * pre-55), in [currency]. Allows the projection engine
     * to keep these balances in the spendable bucket while treating the
     * locked portion as non-liquid — without re-running the per-asset
     * sub-account rollup itself.
     */
    val compositeLiquid: BigDecimal? = BigDecimal.ZERO,
    /**
     * Sum of held CPF sub-account balances flagged non-liquid (MA, future
     * RA-post-55), in [currency]. The projection moves
     * this amount from the spendable pot to the non-spendable bucket so
     * the locked CPF balances are not drawn down alongside cash + ETFs.
     */
    val compositeNonLiquid: BigDecimal? = BigDecimal.ZERO,
    /**
     * Market value of held tax-wrapper positions (US 401(k) / IRA, UK ISA), in
     * [currency]. Included in [totalValue]; never in the composite fields.
     */
    val heldWrapperValue: BigDecimal? = BigDecimal.ZERO,
    val leftOut: List<LeftOut> = emptyList()
)

/**
 * Detailed allocation for a single category. [percentage] is of the known total.
 */
data class CategoryAllocation(
    val category: String,
    val marketValue: BigDecimal?,
    val percentage: BigDecimal?,
    val leftOut: List<LeftOut> = emptyList()
)

/**
 * Response wrapper for allocation data.
 */
data class AllocationResponse(
    override val data: AllocationData = AllocationData()
) : Payload<AllocationData>