package com.beancounter.agent.reads

import com.beancounter.common.utils.KeyGenUtils
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/** Where a kept read stands. */
enum class ReadStatus {
    PENDING,
    DONE,
    FAILED
}

/**
 * One kept read of [subject] for [ownerId] (a `SystemUser.id`): pending while the model
 * reads, then the [httpStatus] and [body] the synchronous read would have answered with.
 * The file read is never stored.
 */
@Entity
@Table(name = "agent_read")
class AgentRead(
    @Id
    val id: String = KeyGenUtils().id,
    @Column(nullable = false, length = 36)
    val ownerId: String,
    @Column(nullable = false, length = 32)
    val subject: String,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val status: ReadStatus,
    val httpStatus: Int? = null,
    @Column(columnDefinition = "text")
    val body: String? = null,
    @Column(nullable = false)
    val createdAt: Instant
)

interface AgentReadRepository : JpaRepository<AgentRead, String> {
    fun countByOwnerIdAndStatusAndCreatedAtAfter(
        ownerId: String,
        status: ReadStatus,
        after: Instant
    ): Long

    fun findByIdAndOwnerId(
        id: String,
        ownerId: String
    ): AgentRead?

    @Transactional
    fun deleteByIdAndOwnerId(
        id: String,
        ownerId: String
    ): Long

    /** Settles a pending read; a read deleted meanwhile stays deleted. */
    @Transactional
    @Modifying
    @Query(
        "update AgentRead r set r.status = :status, r.httpStatus = :httpStatus, r.body = :body " +
            "where r.id = :id and r.status = com.beancounter.agent.reads.ReadStatus.PENDING"
    )
    fun settle(
        id: String,
        status: ReadStatus,
        httpStatus: Int,
        body: String
    ): Int

    @Transactional
    @Modifying
    @Query("delete from AgentRead r where r.createdAt < :cutoff")
    fun deleteCreatedBefore(cutoff: Instant): Int
}