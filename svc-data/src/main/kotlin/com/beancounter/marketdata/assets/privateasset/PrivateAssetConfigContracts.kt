package com.beancounter.marketdata.assets.privateasset

import com.fasterxml.jackson.annotation.JsonInclude
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Optional

/**
 * Request to create or update a private asset configuration. A field it does not have is ignored: an
 * older page still sends `transactionDayOfMonth` and `autoGenerateTransactions`.
 */
data class PrivateAssetConfigRequest(
    // Income settings
    val monthlyRentalIncome: BigDecimal? = null,
    val rentalCurrency: String? = null,
    // Country code for tax jurisdiction (ISO 3166-1 alpha-2, e.g., "NZ", "SG")
    val countryCode: String? = null,
    // Expense settings - management
    val monthlyManagementFee: BigDecimal? = null,
    val managementFeePercent: BigDecimal? = null,
    // Expense settings - property costs
    val monthlyBodyCorporateFee: BigDecimal? = null,
    val annualPropertyTax: BigDecimal? = null,
    val annualInsurance: BigDecimal? = null,
    val monthlyOtherExpenses: BigDecimal? = null,
    // Tax settings - when true, deduct income tax using rate from Currency
    val deductIncomeTax: Boolean? = null,
    // Planning settings
    val isPrimaryResidence: Boolean? = null,
    val liquidationPriority: Int? = null,
    val creditAccountId: String? = null,
    // Pension/Policy payout settings. A rate that is left out keeps the current one; one sent as null clears it,
    // and the policy earns its plan's average.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val expectedReturnRate: Optional<BigDecimal>? = null,
    val payoutAge: Int? = null,
    val monthlyPayoutAmount: BigDecimal? = null,
    val lumpSum: Boolean? = null,
    // Regular contribution amount (e.g., pension contributions, insurance premiums)
    val monthlyContribution: BigDecimal? = null,
    // Cadence of the contribution amount on this asset (MONTHLY or ANNUAL).
    // Defaults MONTHLY on first save so existing callers keep their semantics.
    val contributionFrequency: ContributionFrequency? = null,
    val isPension: Boolean? = null,
    // Composite policy support
    val policyType: PolicyType? = null,
    val lockedUntilDate: LocalDate? = null,
    // CPF-specific settings
    val cpfLifePlan: String? = null,
    val cpfPayoutStartAge: Int? = null,
    // US 401k/IRA + UK ISA specific settings.
    // taxTreatment is validated (not typed as an enum) so an invalid value
    // surfaces as a clear BusinessException rather than a generic Jackson
    // deserialization 400. Valid values: TRADITIONAL | ROTH | TAX_FREE.
    val taxTreatment: String? = null,
    val employeeDeferralPercent: BigDecimal? = null,
    val employerMatchPercent: BigDecimal? = null,
    val employerMatchCapPercent: BigDecimal? = null,
    val withdrawalTaxRate: BigDecimal? = null,
    val subAccounts: List<SubAccountRequest>? = null
)

/**
 * Request to create or update a sub-account within a composite policy asset.
 */
data class SubAccountRequest(
    val code: String,
    val displayName: String? = null,
    val balance: BigDecimal = BigDecimal.ZERO,
    val expectedReturnRate: BigDecimal? = null,
    val feeRate: BigDecimal? = null,
    val liquid: Boolean = true
)

/**
 * Response wrapper for a single private asset configuration.
 */
data class PrivateAssetConfigResponse(
    val data: PrivateAssetConfig
)

/**
 * Response wrapper for multiple private asset configurations.
 */
data class PrivateAssetConfigsResponse(
    val data: Collection<PrivateAssetConfig>,
    val assetNames: Map<String, String> = emptyMap()
)