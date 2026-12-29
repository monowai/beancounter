package com.beancounter.common.contracts

/**
 * TrnId's that were deleted.
 *
 * [siblings] are auto-settled transactions (typically the WITHDRAWAL +
 * DEPOSIT cash legs emitted alongside the parent trade) that share the
 * parent's group key. The UI prompts the user before deleting them; the
 * server does NOT auto-cascade.
 *
 * A cash leg in a portfolio the caller cannot change is deleted with the parent, as they could
 * not be asked to. [data] holds its id too when they can view that portfolio.
 */
data class TrnDeleteResponse(
    override val data: Collection<String> = arrayListOf(),
    val siblings: List<String> = emptyList(),
    /** Set when cash legs were found that may or may not be the deleted trade's: they were left as they are. */
    val warnings: List<String> = emptyList()
) : Payload<Collection<String>>