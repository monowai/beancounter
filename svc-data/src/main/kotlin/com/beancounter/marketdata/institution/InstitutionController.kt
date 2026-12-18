package com.beancounter.marketdata.institution

import com.beancounter.auth.model.AuthConstants
import com.beancounter.marketdata.registration.SystemUserService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The caller's own institutions: list, create, rename and delete.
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
    @GetMapping
    fun getInstitutions(): InstitutionsResponse =
        InstitutionsResponse(
            institutionService.findByOwner(systemUserService.getOrThrow()).map { InstitutionView(it) }
        )

    @PostMapping
    fun createInstitution(
        @RequestBody input: InstitutionInput
    ): ResponseEntity<InstitutionResponse> {
        val created = institutionService.create(systemUserService.getOrThrow(), input.name)
        return ResponseEntity.status(HttpStatus.CREATED).body(InstitutionResponse(InstitutionView(created)))
    }

    @PatchMapping("/{id}")
    fun updateInstitution(
        @PathVariable id: String,
        @RequestBody input: InstitutionInput
    ): InstitutionResponse =
        InstitutionResponse(
            InstitutionView(institutionService.update(id, systemUserService.getOrThrow(), input.name))
        )

    @DeleteMapping("/{id}")
    fun deleteInstitution(
        @PathVariable id: String
    ): ResponseEntity<Void> {
        institutionService.delete(id, systemUserService.getOrThrow())
        return ResponseEntity.noContent().build()
    }
}