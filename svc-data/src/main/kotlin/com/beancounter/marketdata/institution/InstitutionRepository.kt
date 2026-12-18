package com.beancounter.marketdata.institution

import com.beancounter.common.model.Institution
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.Optional

/**
 * CRUD repo for [Institution]. Every read is scoped to one owner.
 */
interface InstitutionRepository : JpaRepository<Institution, String> {
    @Query("SELECT i FROM Institution i WHERE i.owner.id = :ownerId ORDER BY LOWER(i.name), i.name")
    fun findByOwnerId(
        @Param("ownerId") ownerId: String
    ): List<Institution>

    @Query("SELECT i FROM Institution i WHERE i.id = :id AND i.owner.id = :ownerId")
    fun findByIdAndOwnerId(
        @Param("id") id: String,
        @Param("ownerId") ownerId: String
    ): Optional<Institution>

    @Query("SELECT i FROM Institution i WHERE i.name = :name AND i.owner.id = :ownerId")
    fun findByNameAndOwnerId(
        @Param("name") name: String,
        @Param("ownerId") ownerId: String
    ): Optional<Institution>

    /**
     * Bulk idempotent delete of every institution owned by [ownerId]. Call after the
     * owner's assets are gone, so none still names one.
     */
    @Modifying
    @Query("delete from Institution i where i.owner.id = :ownerId")
    fun deleteByOwnerId(
        @Param("ownerId") ownerId: String
    ): Long
}