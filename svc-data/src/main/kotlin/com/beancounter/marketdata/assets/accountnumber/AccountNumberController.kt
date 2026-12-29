package com.beancounter.marketdata.assets.accountnumber

import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

data class AccountNumbersResponse(
    /** By asset id. */
    val data: Map<String, String>
)

data class AccountNumberRequest(
    val accountNumber: String
)

/**
 * The bank's own numbers for the caller's private accounts. User scope only: neither a service
 * nor a widget reads them.
 */
@RestController
@RequestMapping("/assets")
@PreAuthorize("hasAuthority('${AuthConstants.SCOPE_USER}')")
@Tag(
    name = "Assets",
    description = "Asset management operations"
)
class AccountNumberController(
    private val accountNumberService: AccountNumberService
) {
    @GetMapping("/account-numbers")
    @Operation(summary = "The account numbers of the caller's own assets, by asset id")
    fun mine(): AccountNumbersResponse = AccountNumbersResponse(accountNumberService.mine())

    @PutMapping("/{assetId}/account-number")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Set the account number of an asset the caller owns; blank takes it off")
    fun save(
        @PathVariable assetId: String,
        @RequestBody request: AccountNumberRequest
    ) = accountNumberService.save(assetId, request.accountNumber)
}