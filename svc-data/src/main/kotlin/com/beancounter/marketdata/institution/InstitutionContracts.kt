package com.beancounter.marketdata.institution

import com.beancounter.common.contracts.Payload
import com.beancounter.common.model.Institution

/**
 * Input for creating or renaming an institution. Every field is optional on the wire
 * so a PATCH may omit it; create requires a name. [shared] asks for a shared institution
 * and is an admin's to send on create only: a PATCH reads [name] alone and ignores it, so
 * an institution never moves between shared and private.
 */
data class InstitutionInput(
    val name: String? = null,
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
 * [used] whether one of the caller's assets names it.
 */
data class InstitutionView(
    val id: String,
    val name: String,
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
 * one valued most recently leading, then the rest by name. A client shows this order.
 */
data class InstitutionsResponse(
    override var data: List<InstitutionView>
) : Payload<List<InstitutionView>>