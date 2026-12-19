package com.beancounter.marketdata.institution

import com.beancounter.common.contracts.Payload
import com.beancounter.common.model.Institution

/**
 * Input for creating or editing an institution. Every field is optional on the wire so a
 * PATCH may omit it; create requires a name and a [country], an ISO 3166 alpha-2 code in
 * any case. [shared] asks for a shared institution and is an admin's to send on create
 * only: a PATCH reads [name] and [country] and ignores it, so an institution never moves
 * between shared and private.
 */
data class InstitutionInput(
    val name: String? = null,
    val country: String? = null,
    val shared: Boolean? = null
)

/**
 * The institution the caller's assets move to when another of theirs is merged away.
 */
data class InstitutionMergeInput(
    val into: String
)

/**
 * An institution as the caller sees it. The owner is never serialised: [shared] says
 * whether it is in the catalogue every user picks from or is the caller's own,
 * [editable] whether the caller may rename, delete or (their own only) merge it, and
 * [used] whether one of the caller's assets names it. [country] is null only for an
 * institution made before every one had a country: it needs one set.
 */
data class InstitutionView(
    val id: String,
    val name: String,
    val country: String?,
    val shared: Boolean,
    val editable: Boolean,
    val used: Boolean
) {
    companion object {
        /** Shared when it has no owner; editable when it is the caller's own or the caller is an admin. */
        fun of(
            institution: Institution,
            admin: Boolean,
            used: Boolean
        ): InstitutionView {
            val shared = institution.owner == null
            return InstitutionView(
                id = institution.id,
                name = institution.name,
                country = institution.countryCode,
                shared = shared,
                editable = !shared || admin,
                used = used
            )
        }
    }
}

/**
 * Single institution response contract.
 */
data class InstitutionResponse(
    override var data: InstitutionView
) : Payload<InstitutionView>

/**
 * Multiple institutions response contract: the caller's used institutions first, the
 * one valued most recently leading; then the rest by country, the asset's own country
 * first when one was asked about, then by name; institutions with no country last. A
 * client shows this order and groups adjacent items by [InstitutionView.country].
 */
data class InstitutionsResponse(
    override var data: List<InstitutionView>
) : Payload<List<InstitutionView>>