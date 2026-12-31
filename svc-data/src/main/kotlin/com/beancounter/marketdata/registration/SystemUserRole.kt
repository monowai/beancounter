package com.beancounter.marketdata.registration

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.utils.KeyGenUtils
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/** What a user may be granted beyond using their own data. */
enum class SystemRole {
    ADMIN
}

/**
 * [role] held by the user [systemUserId], whichever login they use. Stored only:
 * access is still decided by the scopes of the caller's token.
 */
@Entity
@Table(
    name = "system_user_role",
    uniqueConstraints = [UniqueConstraint(name = "uk_system_user_role", columnNames = ["system_user_id", "role"])]
)
class SystemUserRole(
    @Id
    val id: String = KeyGenUtils().id,
    @Column(nullable = false)
    val systemUserId: String,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    val role: SystemRole,
    @Column(nullable = false)
    val grantedBy: String,
    @Column(nullable = false)
    val grantedAt: Instant = Instant.now()
)

interface SystemUserRoleRepository : JpaRepository<SystemUserRole, String> {
    fun findAllByRole(role: SystemRole): List<SystemUserRole>

    fun existsBySystemUserIdAndRole(
        systemUserId: String,
        role: SystemRole
    ): Boolean

    /** Everyone holding [role], locked so that two removals cannot both leave the other as the last. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByRole(role: SystemRole): List<SystemUserRole>

    fun deleteBySystemUserId(systemUserId: String): Long
}

/** Grants and removes the administrator role. */
@Service
@Transactional
class AdministratorRole(
    private val roles: SystemUserRoleRepository,
    private val activity: UserActivityRepository,
    private val systemUserService: SystemUserService
) {
    /** Make [systemUserId] an administrator; they must be active with a confirmed email address. */
    fun grant(systemUserId: String) {
        val user = systemUserService.findById(systemUserId) ?: throw NotFoundException("No user $systemUserId")
        val refusal =
            when {
                !user.active -> {
                    "An inactive user cannot be an administrator"
                }
                activity.findById(user.id).orElse(null)?.emailConfirmed != true -> {
                    "An administrator needs a confirmed email address"
                }
                else -> {
                    null
                }
            }
        if (refusal != null) throw BusinessException(refusal)
        if (roles.existsBySystemUserIdAndRole(user.id, SystemRole.ADMIN)) return
        roles.save(
            SystemUserRole(
                systemUserId = user.id,
                role = SystemRole.ADMIN,
                grantedBy = systemUserService.getOrThrow().id
            )
        )
    }

    /** Remove the role from [systemUserId], unless no other administrator would be left. */
    fun remove(systemUserId: String) {
        val administrators = roles.findByRole(SystemRole.ADMIN)
        val held = administrators.find { it.systemUserId == systemUserId } ?: return
        if (administrators.size == 1) throw BusinessException("The last administrator cannot be removed")
        roles.delete(held)
    }
}