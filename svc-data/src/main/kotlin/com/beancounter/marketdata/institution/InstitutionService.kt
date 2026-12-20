package com.beancounter.marketdata.institution

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.model.Institution
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.currency.CountryOfCurrency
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
     * first, the most recently valued leading and the never valued last. The rest follow by
     * country: [country], an ISO 3166 alpha-2 code in any case, first when it is given; then
     * the others by code; those with no country last. Within a country they go by name,
     * without regard to case.
     */
    fun list(
        caller: SystemUser,
        admin: Boolean,
        country: String? = null
    ): List<InstitutionView> {
        val home = country?.let { validCountry(it) }
        val use: Map<String, LocalDate?> =
            assetRepository.findInstitutionUse(caller.id).associate { it.institutionId to it.lastValued }
        return institutionRepository
            .findVisible(caller.id)
            .sortedWith(
                compareByDescending<Institution> { it.id in use }
                    .thenComparing({ use[it.id] }, nullsLast(reverseOrder()))
                    .thenBy { countryRank(it.countryCode, home) }
                    .thenBy { it.countryCode.orEmpty() }
                    .thenBy { it.name.lowercase() }
                    .thenBy { it.name }
                    .thenBy { it.id }
            ).map { InstitutionView.of(it, admin, it.id in use) }
    }

    /**
     * The institution of that name and country for the caller: a new private one, unless a
     * shared one or one of their own already has the name (whatever its case) in that
     * country, or in none, which is then returned in its place. One with no country takes
     * this one when the caller may edit it. An admin asking for [shared] gets a new shared
     * one on the same terms.
     */
    @Transactional
    fun create(
        caller: SystemUser,
        admin: Boolean,
        input: InstitutionInput
    ): Created {
        val name = validName(input.name)
        val country = validCountry(input.country)
        val wantsShared = input.shared == true
        if (wantsShared && !admin) {
            throw ForbiddenException(ADMIN_ONLY)
        }
        val existing =
            institutionRepository.findSharedByName(name, country).firstOrNull()
                ?: if (wantsShared) {
                    null
                } else {
                    institutionRepository.findOwnByName(name, country, caller.id).firstOrNull()
                }
        val institution =
            when {
                existing == null -> {
                    institutionRepository.save(
                        Institution(name = name, owner = if (wantsShared) null else caller, countryCode = country)
                    )
                }
                // One made before countries were required takes the country, when the caller may edit it.
                existing.countryCode == null && (existing.owner != null || admin) -> {
                    institutionRepository.save(existing.copy(countryCode = country))
                }
                else -> {
                    existing
                }
            }
        return Created(view(institution, caller, admin), existing == null)
    }

    /**
     * Renames the institution and moves it to another country. An absent field leaves it as
     * it is, but the result must have a country: editing one made before countries were
     * required means giving it one.
     */
    @Transactional
    fun update(
        id: String,
        caller: SystemUser,
        admin: Boolean,
        input: InstitutionInput
    ): InstitutionView {
        val institution = getEditable(id, caller, admin)
        val newName = input.name?.let { validName(it) } ?: institution.name
        val newCountry = validCountry(input.country ?: institution.countryCode)
        if (newName == institution.name && newCountry == institution.countryCode) {
            return view(institution, caller, admin)
        }
        requireUnused(newName, newCountry, institution, caller)
        return view(
            institutionRepository.save(institution.copy(name = newName, countryCode = newCountry)),
            caller,
            admin
        )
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
            requested == null -> current
            requested.isBlank() -> null
            else -> getVisible(requested, owner) { BusinessException(it) }.id
        }

    /**
     * The institution when the caller may see it; another user's is as good as absent, and
     * [missing] is thrown with the message.
     */
    private fun getVisible(
        id: String,
        caller: SystemUser,
        missing: (String) -> RuntimeException = { NotFoundException(it) }
    ): Institution =
        institutionRepository
            .findVisibleById(id, caller.id)
            .orElseThrow { missing(notFound(id)) }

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
     * A name is taken in a country when a shared institution there, or with no country, has
     * it or, for a private institution, when another of the caller's there or with no country
     * does. Case is ignored.
     */
    private fun requireUnused(
        name: String,
        country: String,
        institution: Institution,
        caller: SystemUser
    ) {
        val own =
            if (institution.owner == null) {
                emptyList()
            } else {
                institutionRepository.findOwnByName(name, country, caller.id)
            }
        val taken = (institutionRepository.findSharedByName(name, country) + own).any { it.id != institution.id }
        if (taken) {
            throw BusinessException("Institution with name '$name' already exists in $country")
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
            assetRepository.existsByInstitutionIdAndSystemUserId(institution.id, caller.id)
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

        // The named country, then the other countries, then none.
        private fun countryRank(
            country: String?,
            home: String?
        ): Int =
            when {
                country == null -> 2
                country == home -> 0
                else -> 1
            }

        private fun validCountry(country: String?): String {
            if (country.isNullOrBlank()) {
                throw BusinessException("Institution country is required")
            }
            return CountryOfCurrency.isoCountry(country)
                ?: throw BusinessException("Institution country must be an ISO 3166 two-letter code")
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
    }
}