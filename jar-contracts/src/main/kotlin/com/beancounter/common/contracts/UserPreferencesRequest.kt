package com.beancounter.common.contracts

import com.beancounter.common.model.GroupByPreference
import com.beancounter.common.model.HoldingsView
import com.beancounter.common.model.MilestoneMode
import com.beancounter.common.model.ValueInPreference

/**
 * Request to update user preferences.
 * All fields are optional - only provided fields will be updated.
 * [countryCode]: null leaves the stored country unchanged; blank ("" or spaces) clears it;
 * anything else must be an ISO 3166 alpha-2 code in any case, stored upper case, and an
 * invalid code is a 400.
 */
data class UserPreferencesRequest(
    val preferredName: String? = null,
    val defaultHoldingsView: HoldingsView? = null,
    val defaultValueIn: ValueInPreference? = null,
    val defaultGroupBy: GroupByPreference? = null,
    val baseCurrencyCode: String? = null,
    val reportingCurrencyCode: String? = null,
    val showWeightedIrr: Boolean? = null,
    val enableTwr: Boolean? = null,
    val milestoneMode: MilestoneMode? = null,
    val autoSettle: Boolean? = null,
    val defaultMarket: String? = null,
    val yearOfBirth: Int? = null,
    val monthOfBirth: Int? = null,
    val targetIndependenceAge: Int? = null,
    val lifeExpectancy: Int? = null,
    val defaultPayslipPortfolioId: String? = null,
    val defaultPayslipCashAssetId: String? = null,
    val valuationStaleDays: Int? = null,
    val countryCode: String? = null
)