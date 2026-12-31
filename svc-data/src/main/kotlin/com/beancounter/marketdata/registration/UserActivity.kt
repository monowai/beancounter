package com.beancounter.marketdata.registration

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.slf4j.LoggerFactory
import org.springframework.data.repository.CrudRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * When the SystemUser [systemUserId] was last seen, and whether a sign-in has shown their
 * email address to be confirmed: null until one has said either way.
 */
@Entity
@Table(name = "user_activity")
class UserActivity(
    @Id
    val systemUserId: String,
    @Column(nullable = false)
    var lastSeen: Instant,
    var emailConfirmed: Boolean? = null
)

interface UserActivityRepository : CrudRepository<UserActivity, String>

/**
 * Records that a user was seen. Written at most once an [INTERVAL], so a
 * busy session costs one write an hour, not one per request; a change in
 * whether their email address is confirmed is written at once.
 */
@Service
class UserActivityService(
    private val activity: UserActivityRepository,
    private val clock: Clock = Clock.systemUTC()
) {
    // Not @Transactional: seenQuietly calls it on this instance, past any proxy;
    // each repository call runs in its own transaction.
    fun seen(
        systemUserId: String,
        emailConfirmed: Boolean? = null
    ) {
        val now = clock.instant()
        val row = activity.findById(systemUserId).orElse(null)
        if (row == null) {
            activity.save(UserActivity(systemUserId, now, emailConfirmed))
            return
        }
        // Once confirmed, always confirmed: another of the user's logins may not be.
        val confirmed = if (row.emailConfirmed == true) true else emailConfirmed ?: row.emailConfirmed
        if (confirmed != row.emailConfirmed || row.lastSeen.plus(INTERVAL) <= now) {
            row.lastSeen = now
            row.emailConfirmed = confirmed
            activity.save(row)
        }
    }

    /** Every user's activity, by SystemUser.id. */
    @Transactional(readOnly = true)
    fun byUser(): Map<String, UserActivity> = activity.findAll().associateBy { it.systemUserId }

    /** [seen], logging rather than failing: a missed stamp must never fail the caller's request. */
    fun seenQuietly(
        systemUserId: String,
        emailConfirmed: Boolean? = null
    ) {
        try {
            seen(systemUserId, emailConfirmed)
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: Exception
        ) {
            log.warn("Could not record activity for {}: {}", systemUserId, e.message)
        }
    }

    companion object {
        val INTERVAL: Duration = Duration.ofHours(1)
        private val log = LoggerFactory.getLogger(UserActivityService::class.java)
    }
}