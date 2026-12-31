package com.beancounter.marketdata.registration

import com.beancounter.auth.model.AuthConstants
import com.fasterxml.jackson.annotation.JsonFormat
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate

/** Administrators list every SystemUser, grant and remove the administrator role, and offboard an account. */
@RestController
@RequestMapping("/admin/users")
@PreAuthorize("hasAuthority('${AuthConstants.SCOPE_ADMIN}')")
class AdminUserController(
    private val systemUsers: SystemUserRepository,
    private val activity: UserActivityService,
    private val roles: SystemUserRoleRepository,
    private val administratorRole: AdministratorRole,
    private val offboarding: UserOffboardingService
) {
    /** Most recently seen first; users not seen since tracking began last. */
    @GetMapping
    fun users(): AdminUsersResponse {
        val activityOf = activity.byUser()
        val administrators =
            roles
                .findAll()
                .filter { it.role == SystemRole.ADMIN }
                .map { it.systemUserId }
                .toSet()
        val users =
            systemUsers.findAll().map {
                val seen = activityOf[it.id]
                AdminUser(
                    id = it.id,
                    email = it.email,
                    active = it.active,
                    since = it.since,
                    lastSeen = seen?.lastSeen,
                    emailConfirmed = seen?.emailConfirmed,
                    admin = it.id in administrators
                )
            }
        // Descending with nulls first in the ascending order puts never-seen users last.
        return AdminUsersResponse(users.sortedWith(compareByDescending(nullsFirst()) { it.lastSeen }))
    }

    @PutMapping("/{id}/admin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun grantAdmin(
        @PathVariable id: String
    ) = administratorRole.grant(id)

    @DeleteMapping("/{id}/admin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun removeAdmin(
        @PathVariable id: String
    ) = administratorRole.remove(id)

    /** What offboarding the user would remove. Refused when they cannot be offboarded. */
    @GetMapping("/{id}/offboarding")
    fun offboardingOf(
        @PathVariable id: String
    ): UserOffboardingResponse = UserOffboardingResponse(offboarding.preview(id))

    /** Erase the user's svc-data records and deactivate them. Other services hold their own. */
    @DeleteMapping("/{id}")
    fun offboard(
        @PathVariable id: String
    ): OffboardingResult = offboarding.close(id)
}

/**
 * [emailConfirmed] is null until the user next signs in. [admin] is the stored role, which
 * does not yet decide access.
 */
data class AdminUser(
    val id: String,
    val email: String,
    val active: Boolean,
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val since: LocalDate,
    val lastSeen: Instant?,
    val emailConfirmed: Boolean?,
    val admin: Boolean
)

data class AdminUsersResponse(
    val data: List<AdminUser>
)