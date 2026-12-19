package com.beancounter.marketdata.institution

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Institution
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.assets.AssetRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * The banks and fund managers that hold the assets a user values themselves: a shared
 * catalogue every user picks from and only an admin maintains, plus the private ones a
 * user adds. Nothing a user adds is ever shown to, or changed by, another user.
 */
@Service
class InstitutionService(
    private val institutionRepository: InstitutionRepository,
    private val assetRepository: AssetRepository
) {
    /**
     * The shared institutions and the caller's own. The ones the caller's assets name come
     * first, the most recently valued leading and the never valued last; then the rest by
     * name, without regard to case.
     */
    fun list(
        caller: SystemUser,
        admin: Boolean
    ): List<InstitutionView> {
        val use: Map<String, LocalDate?> =
            assetRepository.findInstitutionUse(caller.id).associate { it.institutionId to it.lastValued }
        return institutionRepository
            .findVisible(caller.id)
            .sortedWith(
                compareByDescending<Institution> { it.id in use }
                    .thenComparing({ use[it.id] }, nullsLast(reverseOrder()))
                    .thenBy { it.name.lowercase() }
                    .thenBy { it.name }
                    .thenBy { it.id }
            ).map { InstitutionView.of(it, admin, it.id in use) }
    }

    /**
     * The institution of that name for the caller: a new private one, unless a shared one
     * or one of their own already has the name (whatever its case), which is then returned
     * in its place. An admin asking for [shared] gets a new shared one on the same terms.
     */
    @Transactional
    fun create(
        caller: SystemUser,
        admin: Boolean,
        input: InstitutionInput
    ): Created {
        val name = validName(input.name)
        val wantsShared = input.shared == true
        if (wantsShared && !admin) {
            throw ForbiddenException(ADMIN_ONLY)
        }
        val existing =
            institutionRepository.findSharedByName(name).firstOrNull()
                ?: if (wantsShared) null else institutionRepository.findOwnByName(name, caller.id).firstOrNull()
        val institution =
            existing ?: institutionRepository.save(Institution(name = name, owner = if (wantsShared) null else caller))
        return Created(view(institution, caller, admin), existing == null)
    }

    /** Renames the institution when [name] is given; an absent name leaves it as it is. */
    @Transactional
    fun update(
        id: String,
        caller: SystemUser,
        admin: Boolean,
        name: String?
    ): InstitutionView {
        val institution = getEditable(id, caller, admin)
        val newName = name?.let { validName(it) } ?: institution.name
        if (newName == institution.name) return view(institution, caller, admin)
        requireUnused(newName, institution, caller)
        return view(institutionRepository.save(institution.copy(name = newName)), caller, admin)
    }

    /**
     * Deletes the institution; the assets that named it, every user's for a shared one,
     * are left without one.
     */
    @Transactional
    fun delete(
        id: String,
        caller: SystemUser,
        admin: Boolean
    ) {
        val institution = getEditable(id, caller, admin)
        assetRepository.clearInstitution(institution.id)
        institutionRepository.deleteById(institution.id)
    }

    /**
     * Moves the caller's assets from their own institution [id] to [into], a shared one or
     * another of theirs, then deletes [id]. No other user's assets move: none can name the
     * caller's private institution.
     */
    @Transactional
    fun merge(
        id: String,
        into: String,
        caller: SystemUser,
        admin: Boolean
    ): InstitutionView {
        if (id == into) {
            throw BusinessException("An institution cannot be merged into itself")
        }
        // Only the caller's own merges away: a shared one, or another user's, is as good as absent.
        val source =
            institutionRepository
                .findOwnById(id, caller.id)
                .orElseThrow { NotFoundException(notFound(id)) }
        val target = getVisible(into, caller)
        assetRepository.moveInstitution(caller.id, source.id, target.id)
        assetRepository.clearInstitution(source.id)
        institutionRepository.deleteById(source.id)
        return view(target, caller, admin)
    }

    /**
     * The institution an owned asset should name after a request asking for [requested]:
     * null leaves [current], blank clears it, anything else must be a shared institution
     * or one of [owner]'s, never another user's.
     */
    fun resolveLink(
        requested: String?,
        current: String?,
        owner: SystemUser
    ): String? =
        when {
            requested == null -> {
                current
            }
            requested.isBlank() -> {
                null
            }
            else -> {
                institutionRepository
                    .findVisibleById(requested, owner.id)
                    .orElseThrow { BusinessException(notFound(requested)) }
                    .id
            }
        }

    /** The institution when the caller may see it; another user's is as good as absent. */
    private fun getVisible(
        id: String,
        caller: SystemUser
    ): Institution =
        institutionRepository
            .findVisibleById(id, caller.id)
            .orElseThrow { NotFoundException(notFound(id)) }

    /** The institution when the caller may change it: their own, or a shared one for an admin. */
    private fun getEditable(
        id: String,
        caller: SystemUser,
        admin: Boolean
    ): Institution {
        val institution = getVisible(id, caller)
        if (institution.owner == null && !admin) {
            throw ForbiddenException(ADMIN_ONLY)
        }
        return institution
    }

    /**
     * A name is taken when a shared institution has it or, for a private institution, when
     * another of the caller's does. Case is ignored.
     */
    private fun requireUnused(
        name: String,
        institution: Institution,
        caller: SystemUser
    ) {
        val own = if (institution.owner == null) emptyList() else institutionRepository.findOwnByName(name, caller.id)
        val taken = (institutionRepository.findSharedByName(name) + own).any { it.id != institution.id }
        if (taken) {
            throw BusinessException("Institution with name '$name' already exists")
        }
    }

    /** The institution as the caller sees it, [InstitutionView.used] read from their assets. */
    private fun view(
        institution: Institution,
        caller: SystemUser,
        admin: Boolean
    ): InstitutionView =
        InstitutionView.of(
            institution,
            admin,
            assetRepository.findInstitutionUse(caller.id).any { it.institutionId == institution.id }
        )

    /** The institution a create settled on, and whether it was made by it. */
    data class Created(
        val institution: InstitutionView,
        val created: Boolean
    )

    companion object {
        /** What a caller who is not an admin is told when they reach for the shared catalogue. */
        const val ADMIN_ONLY = "Only an admin can change a shared institution"

        // The width of institution.name.
        private const val MAX_NAME_LENGTH = 255

        private fun notFound(id: String) = "Institution not found: $id"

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
    }
}