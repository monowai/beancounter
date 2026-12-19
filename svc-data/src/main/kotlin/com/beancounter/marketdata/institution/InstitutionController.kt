package com.beancounter.marketdata.institution

import com.beancounter.auth.model.AuthConstants
import com.beancounter.auth.model.AuthConstants.isAdmin
import com.beancounter.marketdata.registration.SystemUserService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Institutions: the shared catalogue and the caller's own. Any user lists them and
 * creates, renames, deletes and merges their own; only an admin changes a shared one.
 */
@RestController
@RequestMapping("/institutions")
@PreAuthorize(
    "hasAnyAuthority('" + AuthConstants.SCOPE_USER + "', '" + AuthConstants.SCOPE_SYSTEM + "')"
)
class InstitutionController(
    private val institutionService: InstitutionService,
    private val systemUserService: SystemUserService
) {
    /** [country], an ISO 3166 alpha-2 code in any case, puts its institutions first after the used ones. */
    @GetMapping
    fun getInstitutions(
        @RequestParam(required = false) country: String?,
        authentication: Authentication
    ): InstitutionsResponse =
        InstitutionsResponse(
            institutionService.list(systemUserService.getOrThrow(), isAdmin(authentication), country)
        )

    /** 201 for an institution this call made, 200 for one that already had the name. */
    @PostMapping
    fun createInstitution(
        @RequestBody input: InstitutionInput,
        authentication: Authentication
    ): ResponseEntity<InstitutionResponse> {
        val result = institutionService.create(systemUserService.getOrThrow(), isAdmin(authentication), input)
        val status = if (result.created) HttpStatus.CREATED else HttpStatus.OK
        return ResponseEntity.status(status).body(InstitutionResponse(result.institution))
    }

    @PatchMapping("/{id}")
    fun updateInstitution(
        @PathVariable id: String,
        @RequestBody input: InstitutionInput,
        authentication: Authentication
    ): InstitutionResponse =
        InstitutionResponse(
            institutionService.update(id, systemUserService.getOrThrow(), isAdmin(authentication), input)
        )

    @DeleteMapping("/{id}")
    fun deleteInstitution(
        @PathVariable id: String,
        authentication: Authentication
    ): ResponseEntity<Void> {
        institutionService.delete(id, systemUserService.getOrThrow(), isAdmin(authentication))
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{id}/merge")
    fun mergeInstitution(
        @PathVariable id: String,
        @RequestBody input: InstitutionMergeInput,
        authentication: Authentication
    ): InstitutionResponse =
        InstitutionResponse(
            institutionService.merge(id, input.into, systemUserService.getOrThrow(), isAdmin(authentication))
        )
}