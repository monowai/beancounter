package com.beancounter.marketdata.assets.valuation

import com.beancounter.common.contracts.Payload
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.LocalDate

/**
 * How a client takes a listed asset's new value.
 */
enum class ValuationEntry {
    /** One value typed on the row: a balance, or a fund's price. */
    VALUE,

    /** Its value is the sum of its buckets (CPF): entered bucket by bucket, never as one value. */
    EDIT
}

/**
 * One user-valued asset and whether its value is due to be restated.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ValuationAsset(
    val assetId: String,
    /** The code a user reads, owner prefix dropped. */
    val code: String,
    val name: String,
    val category: String,
    val currency: String,
    /** The one country [currency] names; null, and still sent, when it names none (EUR). */
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    val country: String?,
    val institutionId: String? = null,
    val institutionName: String? = null,
    /** The institution's country; null, and still sent, when there is no institution or it has none. */
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    val institutionCountry: String? = null,
    /** The date the owner last stated this asset's value; absent when they never have. */
    val valuedAt: LocalDate? = null,
    val due: Boolean,
    /** How the client takes the new value; decided here, never from the category. */
    val entry: ValuationEntry,
    /**
     * The caller's own active portfolios that hold the asset, in id order. A client shows a
     * balance row for each of these and for no other portfolio: one shared with the caller
     * is never here.
     */
    val portfolioIds: List<String>
)

/**
 * The caller's user-valued assets that a portfolio of their own holds, against their stale
 * window. [assets] keeps each institution's assets together (no institution counts as one).
 * Institutions come in the order of their longest unvalued asset. Within one, the owner's
 * stored order comes first, then the rest by [ValuationAsset.valuedAt], never valued first,
 * then by asset name. A client shows the list in this order and does not sort it again.
 */
data class Valuations(
    val staleDays: Int,
    val dueCount: Int,
    val assets: List<ValuationAsset>
)

/**
 * Valuations response contract.
 */
data class ValuationsResponse(
    override var data: Valuations
) : Payload<Valuations>

/**
 * The assets a request names: for a confirm, those whose current value still stands; for an
 * order, one institution's assets first to last.
 */
data class ValuationConfirmRequest(
    val assetIds: List<String> = emptyList()
)

/**
 * One of the caller's assets that takes an institution and names none.
 */
data class MissingInstitutionAsset(
    val assetId: String,
    /** The code a user reads, owner prefix dropped. */
    val code: String,
    val name: String,
    val category: String,
    val currency: String,
    /** The one country [currency] names; null when it names none (EUR). */
    val country: String?
)

/**
 * The caller's private assets that take an institution and name none, that a portfolio of
 * their own holds, by name. A client lists them in this order.
 */
data class MissingInstitutions(
    val count: Int,
    val assets: List<MissingInstitutionAsset>
)

/**
 * Missing institutions response contract.
 */
data class MissingInstitutionsResponse(
    override var data: MissingInstitutions
) : Payload<MissingInstitutions>