package com.beancounter.marketdata.institution

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.Institution
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.assets.AssetRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * A user's institutions: the banks and fund managers they name to group the assets
 * they value themselves. Every operation is scoped to the owner.
 */
@Service
class InstitutionService(
    private val institutionRepository: InstitutionRepository,
    private val assetRepository: AssetRepository
) {
    fun findByOwner(owner: SystemUser): List<Institution> = institutionRepository.findByOwnerId(owner.id)

    @Transactional
    fun create(
        owner: SystemUser,
        name: String?
    ): Institution {
        val validName = validName(name)
        requireUnused(validName, owner)
        return institutionRepository.save(Institution(name = validName, owner = owner))
    }

    /** Renames the institution when [name] is given; an absent name leaves it as it is. */
    @Transactional
    fun update(
        id: String,
        owner: SystemUser,
        name: String?
    ): Institution {
        val institution = getOwned(id, owner)
        val newName = name?.let { validName(it) } ?: institution.name
        if (newName == institution.name) return institution
        requireUnused(newName, owner)
        return institutionRepository.save(institution.copy(name = newName))
    }

    /** Deletes the institution; the assets that named it are left without one. */
    @Transactional
    fun delete(
        id: String,
        owner: SystemUser
    ) {
        val institution = getOwned(id, owner)
        assetRepository.clearInstitution(institution.id)
        institutionRepository.deleteById(institution.id)
    }

    /**
     * The institution an owned asset should name after a request asking for [requested]:
     * null leaves [current], blank clears it, anything else must be one of [owner]'s.
     */
    fun resolveLink(
        requested: String?,
        current: String?,
        owner: SystemUser
    ): String? =
        when {
            requested == null -> current
            requested.isBlank() -> null
            else -> getOwned(requested, owner).id
        }

    private fun getOwned(
        id: String,
        owner: SystemUser
    ): Institution =
        institutionRepository
            .findByIdAndOwnerId(id, owner.id)
            .orElseThrow { BusinessException("Institution not found: $id") }

    private fun requireUnused(
        name: String,
        owner: SystemUser
    ) {
        if (institutionRepository.findByNameAndOwnerId(name, owner.id).isPresent) {
            throw BusinessException("Institution with name '$name' already exists")
        }
    }

    private fun validName(name: String?): String {
        val trimmed = name.orEmpty().trim()
        if (trimmed.isEmpty()) {
            throw BusinessException("Institution name is required")
        }
        if (trimmed.length > MAX_NAME_LENGTH) {
            throw BusinessException("Institution name is longer than $MAX_NAME_LENGTH characters")
        }
        return trimmed
    }

    private companion object {
        // The width of institution.name.
        const val MAX_NAME_LENGTH = 255
    }
}