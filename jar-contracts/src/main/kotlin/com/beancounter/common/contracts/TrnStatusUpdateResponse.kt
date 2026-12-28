package com.beancounter.common.contracts

import com.beancounter.common.model.Trn

/**
 * Response for a single-trn status update (e.g. Unsettle action).
 *
 * [siblings] are the auto-settled cash legs of the parent, in portfolios the caller can view.
 * On Unsettle they are the legs the server reverted to PROPOSED, or, for a parent whose
 * type does not auto-settle, the legs it deleted: those ids no longer resolve and say only
 * what to refresh. Empty when the parent has no auto-emitted children.
 */
data class TrnStatusUpdateResponse(
    val updated: Trn,
    val siblings: List<String> = emptyList(),
    /** Set when cash legs were found that may or may not be the parent's: they were left as they are. */
    val warnings: List<String> = emptyList()
)