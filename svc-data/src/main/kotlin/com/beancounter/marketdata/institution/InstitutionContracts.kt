package com.beancounter.marketdata.institution

import com.beancounter.common.contracts.Payload
import com.beancounter.common.model.Institution

/**
 * Input for creating or renaming an institution. Every field is optional on the wire
 * so a PATCH may omit it; create requires a name.
 */
data class InstitutionInput(
    val name: String? = null
)

/**
 * An institution as its owner sees it. The owner is never serialised.
 */
data class InstitutionView(
    val id: String,
    val name: String
) {
    constructor(institution: Institution) : this(institution.id, institution.name)
}

/**
 * Single institution response contract.
 */
data class InstitutionResponse(
    override var data: InstitutionView
) : Payload<InstitutionView>

/**
 * Multiple institutions response contract.
 */
data class InstitutionsResponse(
    override var data: List<InstitutionView>
) : Payload<List<InstitutionView>>