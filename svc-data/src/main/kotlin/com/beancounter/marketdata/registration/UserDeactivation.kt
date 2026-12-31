package com.beancounter.marketdata.registration

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * Deactivates a user, taking any stored role with them so that signing up again does not
 * bring it back. Joins the caller's transaction.
 */
@Component
@Transactional
class UserDeactivation(
    private val systemUsers: SystemUserRepository,
    private val roles: SystemUserRoleRepository
) {
    fun deactivate(systemUserId: String) {
        roles.deleteBySystemUserId(systemUserId)
        systemUsers.deactivate(systemUserId)
    }
}