package com.beancounter.marketdata.registration

/**
 * Summary of user's data that can be deleted during offboarding.
 */
data class OffboardingSummaryResponse(
    val portfolioCount: Int,
    val assetCount: Int,
    val taxRateCount: Int,
    val brokerCount: Int = 0
)

/**
 * What offboarding a user would remove, for an administrator to confirm. [ownerIds] are the
 * ids other services may hold the user's data under: their SystemUser.id, then each login's subject.
 */
data class UserOffboarding(
    val ownerIds: List<String>,
    val summary: OffboardingSummaryResponse
)

data class UserOffboardingResponse(
    val data: UserOffboarding
)

/**
 * Result of a deletion operation during offboarding.
 */
data class OffboardingResult(
    val success: Boolean,
    val deletedCount: Int,
    val type: String,
    val message: String? = null
)