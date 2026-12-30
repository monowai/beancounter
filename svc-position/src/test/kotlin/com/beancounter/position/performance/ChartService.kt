package com.beancounter.position.performance

import com.beancounter.auth.TokenService
import com.beancounter.client.FxService
import com.beancounter.client.services.PriceService
import com.beancounter.client.services.TrnService
import com.beancounter.common.contracts.BulkFxRequest
import com.beancounter.common.contracts.BulkFxResponse
import com.beancounter.common.contracts.BulkPriceRequest
import com.beancounter.common.contracts.BulkPriceResponse
import com.beancounter.common.contracts.FxPairResults
import com.beancounter.common.contracts.FxResponse
import com.beancounter.common.contracts.TrnResponse
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Currency
import com.beancounter.common.model.FxRate
import com.beancounter.common.model.IsoCurrencyPair
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.position.irr.fullAccumulator
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.math.BigDecimal
import java.time.LocalDate

/** Charts of [trns], with [closes] and with [rates] of pairs such as `USD>NZD` that depend on the day alone. */
internal fun chartService(
    trns: List<Trn>,
    closes: (Asset, LocalDate) -> String?,
    rates: (String, LocalDate) -> String?
): PerformanceService {
    val assets = trns.map { it.asset }.distinctBy { it.id }
    return performanceService(
        trnService =
            mock<TrnService> {
                on { query(any<Portfolio>(), any()) } doAnswer { asked ->
                    TrnResponse(trns.filter { it.portfolio.id == asked.getArgument<Portfolio>(0).id })
                }
            },
        accumulator = fullAccumulator(),
        priceService =
            mock<PriceService> {
                on { getBulkPrices(any(), any()) } doAnswer { asked ->
                    val request = asked.getArgument<BulkPriceRequest>(0)
                    val wanted = assets.filter { asset -> request.assets.any { it.assetId == asset.id } }
                    BulkPriceResponse(
                        closes =
                            request.dates.associateWith { day ->
                                wanted
                                    .mapNotNull { asset ->
                                        closes(asset, LocalDate.parse(day))?.let { asset.id to BigDecimal(it) }
                                    }.toMap()
                            }
                    )
                }
            },
        fxRateService =
            mock<FxService> {
                on { getRates(any(), any()) } doReturn FxResponse(FxPairResults())
                on { getBulkRates(any(), any()) } doAnswer { asked ->
                    val request = asked.getArgument<BulkFxRequest>(0)
                    BulkFxResponse(request.dates.associateWith { ratesOn(LocalDate.parse(it), request.pairs, rates) })
                }
            },
        tokenService = mock<TokenService> { on { bearerToken } doReturn "token" },
        cacheService = MemoryCache()
    )
}

private fun ratesOn(
    day: LocalDate,
    pairs: Set<IsoCurrencyPair>,
    rates: (String, LocalDate) -> String?
) = FxPairResults(
    pairs
        .mapNotNull { pair ->
            rates("${pair.from}>${pair.to}", day)?.let {
                pair to FxRate(Currency(pair.from), Currency(pair.to), BigDecimal(it), day)
            }
        }.toMap()
)