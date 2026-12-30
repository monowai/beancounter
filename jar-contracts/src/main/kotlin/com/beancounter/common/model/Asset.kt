package com.beancounter.common.model

import com.beancounter.common.input.AssetInput
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.Transient
import jakarta.persistence.UniqueConstraint
import java.time.LocalDate

/**
 * Persistent representation of an instrument traded on a market.
 *
 * @author mikeh
 * @since 2019-01-27
 */
@Entity
@Table(uniqueConstraints = [UniqueConstraint(columnNames = ["code", "marketCode"])])
data class Asset(
    var code: String,
    @Id val id: String = code,
    @JsonInclude(JsonInclude.Include.NON_NULL) var name: String? = null,
    @Transient var market: Market,
    @JsonIgnore val marketCode: String = market.code,
    var priceSymbol: String? = null,
    @JsonIgnore var category: String = "Equity",
    /**
     * Accounting type combining category, currency, and settlement metadata.
     * This is the canonical source for trade currency - replaces the priceSymbol workaround
     * for CASH/PRIVATE markets.
     */
    @ManyToOne(optional = true)
    var accountingType: AccountingType? = null,
    /**
     * Higher-level category for reporting/grouping purposes.
     * If null, falls back to mapping from [category] using [AssetCategory.toReportCategory].
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var reportCategory: String? = null,
    @Transient var assetCategory: AssetCategory =
        AssetCategory(
            category,
            category
        ),
    @ManyToOne val systemUser: SystemUser? = null,
    /**
     * Whether the asset is still in use. An admin sets it for a public asset (a delisting);
     * the owner sets it for their own private asset, which then leaves the valuation list.
     */
    @Enumerated(EnumType.STRING)
    var status: Status = Status.Active,
    var version: String = "1",
    @Transient
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var sector: String? = null,
    @Transient
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var industry: String? = null,
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var expectedReturnRate: Double? = null,
    /**
     * Opts a PRIVATE-market asset into time-weighted performance. Off by default: PRIVATE
     * valuations move on appraisal or snapshot cycles, not market prices, so svc-position
     * leaves them out of TWR unless this is set. Ignored for every other market.
     */
    var includeInPerformance: Boolean = false,
    /**
     * Date this asset's sector/industry classification (or, for ETFs, its sector exposures) was
     * last *attempted*. Drives resume-aware classification refresh — see
     * `ClassificationRefreshService`. Serialized to bc-view so the sector-weightings UI can
     * distinguish "never checked" from "checked, but the provider had no sector data" — an
     * empty exposures list carries no `asOf` of its own, so this field is the only signal
     * available in that case.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var classificationCheckedAt: LocalDate? = null,
    /**
     * OpenFIGI composite FIGI: the identifier shared by this instrument's listings within one
     * country. Stable across ticker changes and providers. Null until FIGI resolves the asset.
     * Not unique per asset: BC markets that share a FIGI country can each hold the instrument.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var compositeFigi: String? = null,
    /** The id of the owner's institution (bank, fund manager) that holds this asset, when the owner has said. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var institutionId: String? = null,
    /** The date the owner last stated this asset's value. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var valuedAt: LocalDate? = null,
    /**
     * The owner's place for this asset among its institution's assets on Update values,
     * lowest first; null until they order it. svc-data orders by it; no client reads it.
     */
    @get:JsonIgnore
    var valuationOrder: Int? = null
) {
    companion object {
        @JvmStatic
        fun of(
            input: AssetInput,
            market: Market,
            status: Status = Status.Active
        ): Asset =
            Asset(
                code = input.code,
                id = input.code,
                name = input.name,
                market = market,
                marketCode = market.code,
                priceSymbol = input.code,
                category = input.category,
                status = status,
                expectedReturnRate = input.expectedReturnRate?.orElse(null),
                includeInPerformance = input.includeInPerformance ?: false
            )
    }

    // Is this asset stored locally?
    @get:JsonIgnore
    @get:Transient
    val isKnown: Boolean
        get() =
            !code.equals(
                id,
                ignoreCase = true
            )

    /**
     * Returns the effective report category for grouping/display.
     * Uses [reportCategory] if explicitly set, otherwise maps from [assetCategory.id].
     * Serialized to JSON but ignored during deserialization (read-only).
     */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val effectiveReportCategory: String
        get() = reportCategory ?: AssetCategory.toReportCategory(assetCategory.id)

    /** Has a market price worth charting. See [AssetTraits]. Read-only in JSON. */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val chartable: Boolean
        get() = AssetTraits.chartable(assetCategory.id)

    /** Can go on a watchlist. See [AssetTraits]. Read-only in JSON. */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val watchable: Boolean
        get() = AssetTraits.watchable(assetCategory.id, market.code)

    /** News can be found for it. See [AssetTraits]. Read-only in JSON. */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val hasNews: Boolean
        get() = AssetTraits.hasNews(assetCategory.id, market.code)

    /** Cash or a bank account, with a balance rather than a trade. See [AssetTraits]. Read-only in JSON. */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val cashLike: Boolean
        get() = AssetTraits.cashLike(assetCategory.id)

    /** Is held at an institution the owner can name. See [AssetTraits]. Read-only in JSON. */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val takesInstitution: Boolean
        get() = AssetTraits.takesInstitution(assetCategory.id, market.code)

    /** The code a user reads, owner prefix dropped. See [AssetTraits]. Read-only in JSON. */
    @get:Transient
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val displayCode: String
        get() = AssetTraits.displayCode(code)

    override fun toString(): String = "Asset(code=$code, name=$name)"
}