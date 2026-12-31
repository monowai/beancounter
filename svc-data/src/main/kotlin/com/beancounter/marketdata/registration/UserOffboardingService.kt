package com.beancounter.marketdata.registration

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.SystemUser
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * An administrator closes another user's account. Refused for the administrator's own
 * account, and for a user who still holds the administrator role.
 */
@Service
@Transactional
class UserOffboardingService(
    private val offboarding: OffboardingService,
    private val systemUserService: SystemUserService,
    private val roles: SystemUserRoleRepository
) {
    /** What closing [systemUserId]'s account would remove; refused as [close] is. */
    fun preview(systemUserId: String): UserOffboarding {
        val user = closable(systemUserId)
        return UserOffboarding(
            ownerIds = listOf(user.id, user.auth0, user.googleId, user.appleId).filter { it.isNotBlank() },
            summary = offboarding.summaryOf(user)
        )
    }

    /** Close [systemUserId]'s account, as they could themselves. */
    fun close(systemUserId: String): OffboardingResult = offboarding.close(closable(systemUserId))

    private fun closable(systemUserId: String): SystemUser {
        val user = systemUserService.findById(systemUserId) ?: throw NotFoundException("No user $systemUserId")
        val refusal =
            when {
                user.id == systemUserService.getActiveUser()?.id -> {
                    "Close your own account from Settings"
                }
                roles.existsBySystemUserIdAndRole(user.id, SystemRole.ADMIN) -> {
                    "Remove the administrator role before offboarding this user"
                }
                else -> {
                    null
                }
            }
        return if (refusal == null) user else throw BusinessException(refusal)
    }
}