package com.beancounter.common.contracts

import com.beancounter.common.model.Trn

/**
 * Response for a single-trn status update (e.g. Unsettle action).
 *
 * [siblings] are auto-settled transactions linked to the parent by
 * `callerRef.batch == parent.callerRef.callerId AND provider == BC-AUTO`.
 * On Unsettle they are the legs the server reverted to PROPOSED, or, for a parent whose
 * type does not auto-settle, the legs it deleted: those ids no longer resolve and say only
 * what to refresh. Empty when the parent has no auto-emitted children.
 */
data class TrnStatusUpdateResponse(
    val updated: Trn,
    val siblings: List<String> = emptyList()
)