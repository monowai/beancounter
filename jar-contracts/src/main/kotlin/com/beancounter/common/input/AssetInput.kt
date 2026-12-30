package com.beancounter.common.input

import com.beancounter.common.model.Asset
import com.beancounter.common.model.AssetCategory
import com.beancounter.common.model.AssetTraits
import com.beancounter.common.model.Currency
import com.beancounter.common.model.Status
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import java.util.Optional

/**
 * Payload to create an Asset.
 */
data class AssetInput(
    var market: String,
    var code: String,
    // Enricher should fill this in if it is not supplied
    val name: String? = null,
    @JsonIgnore var resolvedAsset: Asset? = null,
    val currency: String? = null,
    // Case in-sensitive assetCategory ID
    val category: String = "Equity",
    val owner: String = "",
    // Expected annual return rate (as decimal, e.g., 0.03 for 3%). An update that leaves it out keeps the current
    // one, and one that sends null clears it: the asset then has no rate of its own.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val expectedReturnRate: Optional<Double>? = null,
    // Admin override for the ticker symbol used by price providers (e.g. "BN4.SI" for Keppel Corp on MarketStack).
    val priceSymbol: String? = null,
    // Opt a PRIVATE asset into time-weighted performance. null leaves the current setting.
    val includeInPerformance: Boolean? = null,
    // The owner's institution that holds this asset. null leaves the current setting, blank clears it.
    val institutionId: String? = null,
    // Whether the owner still uses a PRIVATE asset. null leaves the current setting (Active on create).
    val status: Status? = null
) {
    companion object {
        @JvmStatic
        val cashAsset = "CASH"

        @JvmStatic
        fun toCash(
            currency: Currency,
            name: String
        ): AssetInput =
            AssetInput(
                "CASH",
                code = name,
                name = name,
                currency = currency.code,
                category = cashAsset
            )

        @JvmStatic
        fun toRealEstate(
            currency: Currency,
            code: String,
            name: String,
            owner: String
        ): AssetInput =
            AssetInput(
                AssetTraits.PRIVATE_MARKET,
                code = code,
                name = name,
                currency = currency.code,
                category = AssetCategory.RE,
                owner = owner
            )

        /**
         * Create a user-scoped bank account asset (savings, current, mortgage, etc.)
         */
        @JvmStatic
        fun toAccount(
            currency: Currency,
            code: String,
            name: String,
            owner: String
        ): AssetInput =
            AssetInput(
                AssetTraits.PRIVATE_MARKET,
                code = code,
                name = name,
                currency = currency.code,
                category = AssetCategory.ACCOUNT,
                owner = owner
            )

        /**
         * Create a user-scoped retirement fund asset (pension, CPF, ILP, etc.)
         */
        @JvmStatic
        fun toPolicy(
            currency: Currency,
            code: String,
            name: String,
            owner: String,
            expectedReturnRate: Double? = null
        ): AssetInput =
            AssetInput(
                AssetTraits.PRIVATE_MARKET,
                code = code,
                name = name,
                currency = currency.code,
                category = AssetCategory.POLICY,
                owner = owner,
                expectedReturnRate = expectedReturnRate?.let { Optional.of(it) }
            )
    }
}