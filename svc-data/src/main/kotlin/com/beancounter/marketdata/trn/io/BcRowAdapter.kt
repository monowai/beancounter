package com.beancounter.marketdata.trn.io

import com.beancounter.client.ingest.AssetIngestService
import com.beancounter.client.ingest.RowAdapter
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.input.AssetInput
import com.beancounter.common.input.TrnInput
import com.beancounter.common.input.TrustedTrnImportRequest
import com.beancounter.common.model.Asset
import com.beancounter.common.model.CallerRef
import com.beancounter.common.model.Market
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.common.utils.BcJson
import com.beancounter.common.utils.CashUtils
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.MathUtils
import com.beancounter.marketdata.trn.CashTrnServices
import com.beancounter.marketdata.trn.io.TrnIoDefinition.Columns
import org.springframework.stereotype.Service
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Maps BC compatible delimited data to the domain model
 */
@Service
class BcRowAdapter(
    val assetIngestService: AssetIngestService,
    val cashTrnServices: CashTrnServices,
    val cashUtils: CashUtils = CashUtils(),
    val dateUtils: DateUtils = DateUtils(),
    val objectMapper: ObjectMapper = BcJson.objectMapper
) : RowAdapter {
    override fun transform(trustedTrnImportRequest: TrustedTrnImportRequest): TrnInput {
        val trnType = TrnType.valueOf(trustedTrnImportRequest.row[Columns.Type.ordinal].trim())
        val asset = resolveAsset(trustedTrnImportRequest)
        validateTradeDate(trustedTrnImportRequest.row, asset.market)
        val ownerId = trustedTrnImportRequest.portfolio.owner.id
        val cashAssetId = getCashAssetId(trnType, asset, trustedTrnImportRequest.row, ownerId)

        return createTrnInput(trustedTrnImportRequest, trnType, asset, cashAssetId)
    }

    /**
     * A proposed trade is a plan and may carry any date. A settled one cannot be dated
     * after today on its market's clock. A rejected import fails where no user sees it:
     * the CSV consumer dead-letters the message.
     */
    private fun validateTradeDate(
        row: List<String>,
        market: Market
    ) {
        if (getStatus(row) == TrnStatus.PROPOSED) return
        val tradeDate = dateUtils.getDate(row[Columns.Date.ordinal].trim())
        if (DateUtils.isAfterMarketToday(tradeDate, market)) {
            throw BusinessException("Rejecting the forward dated trade date of $tradeDate")
        }
    }

    private fun resolveAsset(trustedTrnImportRequest: TrustedTrnImportRequest): Asset {
        val marketCode = trustedTrnImportRequest.row[Columns.Market.ordinal].trim()
        val assetCode = trustedTrnImportRequest.row[Columns.Code.ordinal].trim()

        return assetIngestService.resolveAsset(
            AssetInput(
                market = marketCode,
                code = assetCode,
                name = trustedTrnImportRequest.row[Columns.Name.ordinal].trim(),
                owner = trustedTrnImportRequest.portfolio.owner.id
            )
        )
    }

    private fun getCashAssetId(
        trnType: TrnType,
        asset: Asset,
        row: List<String>,
        ownerId: String
    ): String? {
        val cashCurrency = row[Columns.CashCurrency.ordinal].trim()
        val cashAccount = row[Columns.CashAccount.ordinal].trim()

        val cashAsset: Asset? =
            if (TrnType.isCash(trnType)) {
                asset
            } else if (trnType != TrnType.FX_BUY && cashAccount.isEmpty() && cashUtils.isCash(asset)) {
                // Asset is a bank/trade account — settle to itself. FX_BUY is excluded:
                // its asset is the *bought* currency, while the cash/sell leg is a
                // different currency carried in CashCurrency. Self-settling would debit
                // the bought currency and silently drop the sell-side leg.
                asset
            } else {
                // Resolve at import time (rather than leaving cashAssetId null for the
                // mapper to fill in later) so the self-settle branches above can compare
                // against this resolved trade asset. TrnInputMapper.map subsequently calls
                // CashTrnServices.getCashAsset again with this resolved UUID — an
                // intentional double-pass, cheap because the UUID tier short-circuits
                // before the broker/generic-currency tiers run a second time.
                cashTrnServices.getCashAsset(trnType, cashAccount, cashCurrency, ownerId, getBrokerId(row))
            }
        return cashAsset?.id
    }

    private fun createTrnInput(
        trustedTrnImportRequest: TrustedTrnImportRequest,
        trnType: TrnType,
        asset: Asset,
        cashAssetId: String?
    ): TrnInput {
        val row = trustedTrnImportRequest.row
        val quantity = MathUtils.nullSafe(MathUtils.parse(row[Columns.Quantity.ordinal]))
        val price = MathUtils.nullSafe(MathUtils.parse(row[Columns.Price.ordinal]))
        val fees = MathUtils.nullSafe(MathUtils.parse(row[Columns.Fees.ordinal]))
        val tradeBaseRate = MathUtils.parse(row[Columns.BaseRate.ordinal])
        val tradeAmount = MathUtils.nullSafe(MathUtils.parse(row[Columns.TradeAmount.ordinal]))
        val tradeCurrency = getTradeCurrency(row, asset)
        val cashCurrency = row[Columns.CashCurrency.ordinal].trim()
        val status = getStatus(row)

        val brokerId = getBrokerId(row)

        return TrnInput(
            callerRef =
                CallerRef(
                    trustedTrnImportRequest.portfolio.owner.id,
                    row[Columns.Batch.ordinal].trim(),
                    row[Columns.CallerId.ordinal].trim()
                ),
            assetId = asset.id,
            trnType = trnType,
            quantity = quantity,
            tradeCurrency = tradeCurrency,
            tradeBaseRate = tradeBaseRate,
            tradeDate = dateUtils.getDate(row[Columns.Date.ordinal].trim()),
            tradeAmount = tradeAmount,
            cashAmount = MathUtils.parse(row[Columns.CashAmount.ordinal]),
            cashCurrency = cashCurrency,
            cashAssetId = cashAssetId,
            fees = fees,
            // An optional trailing column: rows written before it existed carry no tax.
            tax = MathUtils.nullSafe(MathUtils.parse(row.getOrNull(Columns.Tax.ordinal))),
            price = price,
            comments = row[Columns.Comments.ordinal],
            status = status,
            brokerId = brokerId,
            subAccounts = getSubAccounts(row),
            costDate = getCostDate(row)
        )
    }

    // An optional trailing column: rows written before it existed have none.
    private fun getCostDate(row: List<String>): LocalDate? =
        row
            .getOrNull(Columns.CostDate.ordinal)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { dateUtils.getDate(it) }

    private fun getBrokerId(row: List<String>): String? {
        // Handle backwards compatibility: if broker column doesn't exist or is empty, return null
        if (row.size <= Columns.Broker.ordinal) {
            return null
        }
        val brokerValue = row[Columns.Broker.ordinal].trim()
        return brokerValue.ifEmpty { null }
    }

    private fun getSubAccounts(row: List<String>): Map<String, BigDecimal>? {
        if (row.size <= Columns.SubAccounts.ordinal) {
            return null
        }
        val value = row[Columns.SubAccounts.ordinal].trim()
        if (value.isEmpty()) {
            return null
        }
        return objectMapper.readValue(value, object : TypeReference<Map<String, BigDecimal>>() {})
    }

    private fun getStatus(row: List<String>): TrnStatus {
        // Handle backwards compatibility: if status column doesn't exist or is empty, default to SETTLED
        if (row.size <= Columns.Status.ordinal) {
            return TrnStatus.SETTLED
        }
        val statusValue = row[Columns.Status.ordinal].trim()
        return if (statusValue.isEmpty()) {
            TrnStatus.SETTLED
        } else {
            TrnStatus.valueOf(statusValue)
        }
    }

    private fun getTradeCurrency(
        row: List<String>,
        asset: Asset
    ): String =
        if (row[Columns.TradeCurrency.ordinal].isEmpty()) {
            asset.accountingType?.currency?.code ?: asset.market.currency.code
        } else {
            row[Columns.TradeCurrency.ordinal].trim()
        }
}