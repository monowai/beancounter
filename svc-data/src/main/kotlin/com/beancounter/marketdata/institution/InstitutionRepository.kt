package com.beancounter.marketdata.institution

import com.beancounter.common.model.Institution
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.Optional

/**
 * CRUD repo for [Institution]. Every read a user drives is scoped to what that user may
 * see: the shared institutions (no owner) and their own, never another user's.
 */
interface InstitutionRepository : JpaRepository<Institution, String> {
    /** The shared institutions and [ownerId]'s own. */
    @Query("SELECT i FROM Institution i LEFT JOIN i.owner o WHERE o IS NULL OR o.id = :ownerId")
    fun findVisible(
        @Param("ownerId") ownerId: String
    ): List<Institution>

    /** The institution [id] when it is shared or [ownerId]'s own. */
    @Query("SELECT i FROM Institution i LEFT JOIN i.owner o WHERE i.id = :id AND (o IS NULL OR o.id = :ownerId)")
    fun findVisibleById(
        @Param("id") id: String,
        @Param("ownerId") ownerId: String
    ): Optional<Institution>

    /** The institution [id] when it is [ownerId]'s own; never a shared one. */
    @Query("SELECT i FROM Institution i WHERE i.id = :id AND i.owner.id = :ownerId")
    fun findOwnById(
        @Param("id") id: String,
        @Param("ownerId") ownerId: String
    ): Optional<Institution>

    /**
     * [ownerId]'s own institutions of that name, whatever its case, in [country] or in none:
     * one made before countries were required is the same institution. Those in [country]
     * come first.
     */
    @Query(
        "SELECT i FROM Institution i WHERE LOWER(i.name) = LOWER(:name) " +
            "AND (i.countryCode = :country OR i.countryCode IS NULL) " +
            "AND i.owner.id = :ownerId ORDER BY CASE WHEN i.countryCode IS NULL THEN 1 ELSE 0 END, i.id"
    )
    fun findOwnByName(
        @Param("name") name: String,
        @Param("country") country: String,
        @Param("ownerId") ownerId: String
    ): List<Institution>

    /**
     * The shared institutions of that name, whatever its case, in [country] or in none, as
     * [findOwnByName]. Those in [country] come first.
     */
    @Query(
        "SELECT i FROM Institution i WHERE LOWER(i.name) = LOWER(:name) " +
            "AND (i.countryCode = :country OR i.countryCode IS NULL) " +
            "AND i.owner IS NULL ORDER BY CASE WHEN i.countryCode IS NULL THEN 1 ELSE 0 END, i.id"
    )
    fun findSharedByName(
        @Param("name") name: String,
        @Param("country") country: String
    ): List<Institution>

    /**
     * Bulk idempotent delete of every institution owned by [ownerId]; shared ones have no
     * owner and stay. Call after the owner's assets are gone, so none still names one.
     */
    @Modifying
    @Query("delete from Institution i where i.owner.id = :ownerId")
    fun deleteByOwnerId(
        @Param("ownerId") ownerId: String
    ): Long
}