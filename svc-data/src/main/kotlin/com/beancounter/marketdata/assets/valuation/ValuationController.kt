package com.beancounter.marketdata.assets.valuation

import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The caller's user-valued assets and which are due to be revalued.
 *
 * User scope only: the owner is the signed-in user, which a service (M2M) token does not have.
 */
@RestController
@RequestMapping("/assets/valuations")
@PreAuthorize("hasAuthority('${AuthConstants.SCOPE_USER}')")
@Tag(
    name = "Assets",
    description = "Asset management operations"
)
class ValuationController(
    private val valuationService: ValuationService
) {
    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "The caller's bank accounts, private funds and retirement funds, and which are due to be revalued"
    )
    fun getValuations(): ValuationsResponse = ValuationsResponse(valuationService.valuations())

    @PostMapping(
        value = ["/confirm"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(summary = "Confirm that the current value of each asset still stands today")
    fun confirm(
        @RequestBody request: ValuationConfirmRequest
    ): ValuationsResponse = ValuationsResponse(valuationService.confirm(request.assetIds))

    @PutMapping(
        value = ["/order"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(summary = "Store the caller's order of one institution's assets")
    fun order(
        @RequestBody request: ValuationConfirmRequest
    ): ValuationsResponse = ValuationsResponse(valuationService.order(request.assetIds))
}