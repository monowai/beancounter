package com.beancounter.marketdata.assets.valuation

import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The caller's assets that still need an institution named.
 *
 * User scope only: the owner is the signed-in user, which a service (M2M) token does not have.
 */
@RestController
@RequestMapping("/assets/institutions")
@PreAuthorize("hasAuthority('${AuthConstants.SCOPE_USER}')")
@Tag(
    name = "Assets",
    description = "Asset management operations"
)
class MissingInstitutionController(
    private val valuationService: ValuationService
) {
    @GetMapping(
        value = ["/missing"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(summary = "The caller's held private assets that take an institution and name none")
    fun getMissing(): MissingInstitutionsResponse = MissingInstitutionsResponse(valuationService.missingInstitutions())
}