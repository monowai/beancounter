package com.beancounter.marketdata.institution

import com.beancounter.auth.MockAuthConfig
import com.beancounter.auth.model.AuthConstants
import com.beancounter.auth.model.Registration
import com.beancounter.common.contracts.AssetRequest
import com.beancounter.common.input.AssetInput
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Institution
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.Constants.Companion.USD
import com.beancounter.marketdata.SpringMvcDbTest
import com.beancounter.marketdata.assets.AssetRepository
import com.beancounter.marketdata.assets.AssetService
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.LocalDate

private const val INSTITUTIONS = "/institutions"
private const val NAME_COLUMN_LENGTH = 255
private const val US = "US"

/**
 * Institutions over HTTP: a catalogue every user picks from and only an admin maintains,
 * plus the private ones a user adds, which no other user ever sees or changes.
 */
@SpringMvcDbTest
internal class InstitutionControllerTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var mockAuthConfig: MockAuthConfig

    @Autowired
    private lateinit var registration: Registration

    @Autowired
    private lateinit var assetService: AssetService

    @Autowired
    private lateinit var assetRepository: AssetRepository

    @Autowired
    private lateinit var institutionRepository: InstitutionRepository

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    private fun login(id: String): SystemUser {
        val user = SystemUser(id = id, email = "$id@test.com")
        mockAuthConfig.login(user, registration)
        return user
    }

    // The test token carries the admin scope, so a plain user is given the user authority alone.
    private fun asUser(user: SystemUser): RequestPostProcessor =
        jwt().jwt(mockAuthConfig.getUserToken(user)).authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_USER))

    private fun asAdmin(user: SystemUser): RequestPostProcessor =
        jwt()
            .jwt(mockAuthConfig.getUserToken(user))
            .authorities(
                SimpleGrantedAuthority(AuthConstants.SCOPE_USER),
                SimpleGrantedAuthority(AuthConstants.SCOPE_ADMIN)
            )

    private fun postBody(
        caller: RequestPostProcessor,
        path: String,
        body: String
    ): ResultActions =
        mockMvc.perform(
            post(path)
                .with(caller)
                .with(csrf())
                .content(body)
                .contentType(APPLICATION_JSON)
        )

    private fun postName(
        user: SystemUser,
        name: String,
        country: String = US
    ): ResultActions = postBody(asUser(user), INSTITUTIONS, """{"name":"$name","country":"$country"}""")

    private fun postShared(
        caller: RequestPostProcessor,
        name: String,
        country: String = US
    ): ResultActions = postBody(caller, INSTITUTIONS, """{"name":"$name","country":"$country","shared":true}""")

    private fun merge(
        user: SystemUser,
        id: String,
        into: String
    ): ResultActions = postBody(asUser(user), "$INSTITUTIONS/$id/merge", """{"into":"$into"}""")

    private fun patchBody(
        caller: RequestPostProcessor,
        id: String,
        body: String
    ): ResultActions =
        mockMvc.perform(
            patch("$INSTITUTIONS/{id}", id)
                .with(caller)
                .with(csrf())
                .content(body)
                .contentType(APPLICATION_JSON)
        )

    private fun deleteBy(
        caller: RequestPostProcessor,
        id: String
    ): ResultActions = mockMvc.perform(delete("$INSTITUTIONS/{id}", id).with(caller).with(csrf()))

    private fun create(
        user: SystemUser,
        name: String,
        country: String = US
    ): String {
        val body =
            postName(user, name, country)
                .andExpect(status().isCreated)
                .andReturn()
                .response.contentAsString
        return JsonPath.read(body, "$.data.id")
    }

    /** A shared institution, as an admin's create leaves it. */
    private fun shared(
        name: String,
        country: String? = US
    ): Institution = institutionRepository.save(Institution(name = name, countryCode = country))

    private fun list(
        caller: RequestPostProcessor,
        country: String? = null
    ): String =
        mockMvc
            .perform(get(INSTITUTIONS).with(caller).apply { country?.let { param("country", it) } })
            .andExpect(status().isOk)
            .andReturn()
            .response.contentAsString

    private fun ids(
        body: String,
        ours: Collection<String>
    ): List<String> = JsonPath.read<List<String>>(body, "$.data[*].id").filter { it in ours }

    private fun names(user: SystemUser): List<String> = JsonPath.read(list(asUser(user)), "$.data[*].name")

    private fun ownNames(user: SystemUser): List<String> =
        JsonPath.read(list(asUser(user)), "$.data[?(@.shared == false)].name")

    private fun row(
        body: String,
        id: String
    ): Map<String, Any> = JsonPath.read<List<Map<String, Any>>>(body, "$.data[?(@.id == '$id')]").single()

    private fun account(
        user: SystemUser,
        code: String,
        institutionId: String?,
        valuedAt: LocalDate? = null
    ): Asset {
        val asset =
            assetService
                .handle(
                    AssetRequest(
                        mapOf(
                            code to
                                AssetInput
                                    .toAccount(USD, code, "Account $code", user.id)
                                    .copy(institutionId = institutionId)
                        )
                    )
                ).data
                .getValue(code)
        valuedAt?.let { assetRepository.stampValuedAt(listOf(asset.id), it) }
        return asset
    }

    private fun link(asset: Asset): String? = assetRepository.findById(asset.id).get().institutionId

    private fun stored(id: String): Institution? = institutionRepository.findById(id).orElse(null)

    @Test
    fun `should create a private institution with a trimmed name that only its owner may edit`() {
        val user = login("inst-create")

        val body =
            postName(user, "  First Bank  ")
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.data.name").value("First Bank"))
                .andExpect(jsonPath("$.data.country").value(US))
                .andExpect(jsonPath("$.data.id").isNotEmpty)
                .andExpect(jsonPath("$.data.shared").value(false))
                .andExpect(jsonPath("$.data.editable").value(true))
                .andExpect(jsonPath("$.data.used").value(false))
                .andReturn()
                .response.contentAsString

        val fields: Map<String, Any> = JsonPath.read(body, "$.data")
        assertThat(fields.keys).containsExactlyInAnyOrder("id", "name", "country", "shared", "editable", "used")
    }

    @Test
    fun `should list the shared institutions and the caller's own, never another user's`() {
        val user = login("inst-list")
        val other = login("inst-list-other")
        val catalogue = shared("List Shared Bank")
        val mine = create(user, "List Mine")
        val theirs = create(other, "List Theirs")

        val body = list(asUser(user))

        assertThat(
            JsonPath.read<List<String>>(body, "$.data[*].id")
        ).contains(catalogue.id, mine).doesNotContain(theirs)
        assertThat(row(body, catalogue.id))
            .containsEntry("shared", true)
            .containsEntry("editable", false)
            .containsEntry("used", false)
        assertThat(row(body, mine)).containsEntry("shared", false).containsEntry("editable", true)
        assertThat(body).doesNotContain("owner").doesNotContain(user.email).doesNotContain("List Theirs")
    }

    @Test
    fun `should show a shared institution as editable to an admin only`() {
        val user = login("inst-admin-view")
        val catalogue = shared("Admin View Bank")

        assertThat(row(list(asAdmin(user)), catalogue.id)).containsEntry("editable", true)
        assertThat(row(list(asUser(user)), catalogue.id)).containsEntry("editable", false)
    }

    @Test
    fun `should list used institutions first by latest valued date then the rest by name`() {
        val user = login("inst-order")
        val other = login("inst-order-other")
        val unusedZ = create(user, "order zulu")
        val unusedA = create(user, "Order Alpha")
        val usedNoDate = create(user, "Order Undated")
        val usedOld = create(user, "Order Aardvark")
        val usedRecent = shared("Order Recent Shared")
        val othersOnly = shared("Order Others Use")
        val today = LocalDate.now()
        account(user, "INST-ORD-1", usedOld, today.minusDays(40))
        account(user, "INST-ORD-2", usedRecent.id, today.minusDays(50))
        account(user, "INST-ORD-3", usedRecent.id, today.minusDays(2))
        account(user, "INST-ORD-4", usedNoDate)
        account(other, "INST-ORD-5", othersOnly.id, today)

        val body = list(asUser(user))
        val ours = setOf(unusedZ, unusedA, usedNoDate, usedOld, usedRecent.id, othersOnly.id)

        assertThat(JsonPath.read<List<String>>(body, "$.data[*].id").filter { it in ours })
            .containsExactly(usedRecent.id, usedOld, usedNoDate, unusedA, othersOnly.id, unusedZ)
        assertThat(row(body, usedRecent.id)).containsEntry("used", true)
        assertThat(row(body, usedNoDate)).containsEntry("used", true)
        assertThat(row(body, othersOnly.id)).containsEntry("used", false)
    }

    @Test
    fun `should reject a blank name`() {
        val user = login("inst-blank")

        postName(user, "   ").andExpect(status().isBadRequest)

        assertThat(ownNames(user)).isEmpty()
    }

    @Test
    fun `should reject a name longer than the column`() {
        val user = login("inst-long")

        postName(user, "x".repeat(NAME_COLUMN_LENGTH + 1)).andExpect(status().isBadRequest)
        postName(user, "x".repeat(NAME_COLUMN_LENGTH)).andExpect(status().isCreated)
    }

    @Test
    fun `should return the caller's existing institution for a name they already use`() {
        val user = login("inst-dup")
        val other = login("inst-dup-other")
        val id = create(user, "Dup Name")

        postName(user, " dup name ")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(id))
            .andExpect(jsonPath("$.data.name").value("Dup Name"))
        postName(other, "Dup Name").andExpect(status().isCreated)

        assertThat(ownNames(user)).containsExactly("Dup Name")
    }

    @Test
    fun `should return the shared institution in place of a private one of the same name`() {
        val user = login("inst-shared-dup")
        val catalogue = shared("Catalogue Bank")

        postName(user, "catalogue bank")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(catalogue.id))
            .andExpect(jsonPath("$.data.shared").value(true))
            .andExpect(jsonPath("$.data.editable").value(false))

        assertThat(ownNames(user)).isEmpty()
    }

    @Test
    fun `should let an admin create a shared institution every user then sees`() {
        val admin = login("inst-admin-create")
        val user = login("inst-admin-create-reader")

        val body =
            postShared(asAdmin(admin), "Admin Made Bank")
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.data.shared").value(true))
                .andExpect(jsonPath("$.data.editable").value(true))
                .andReturn()
                .response.contentAsString
        val id: String = JsonPath.read(body, "$.data.id")

        assertThat(stored(id)?.owner).isNull()
        assertThat(row(list(asUser(user)), id)).containsEntry("shared", true).containsEntry("editable", false)
    }

    @Test
    fun `should keep shared names unique whatever their case`() {
        val admin = login("inst-admin-unique")
        val first = shared("Unique Shared Bank")
        val second = shared("Unique Other Bank")

        postShared(asAdmin(admin), "UNIQUE SHARED BANK")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(first.id))
        patchBody(asAdmin(admin), second.id, """{"name":"unique shared bank"}""").andExpect(status().isBadRequest)

        assertThat(stored(second.id)?.name).isEqualTo("Unique Other Bank")
        assertThat(institutionRepository.findAll().count { it.name.equals("Unique Shared Bank", ignoreCase = true) })
            .isEqualTo(1)
    }

    @Test
    fun `should not let a user who is not an admin create a shared institution`() {
        val user = login("inst-attack-create")

        postShared(asUser(user), "Attack Shared Bank").andExpect(status().isForbidden)

        assertThat(institutionRepository.findAll().map { it.name }).doesNotContain("Attack Shared Bank")
    }

    @Test
    fun `should not let a user who is not an admin rename or delete a shared institution`() {
        val user = login("inst-attack-shared")
        val catalogue = shared("Guarded Bank")
        val asset = account(user, "INST-GUARD", catalogue.id)

        patchBody(asUser(user), catalogue.id, """{"name":"Defaced"}""").andExpect(status().isForbidden)
        deleteBy(asUser(user), catalogue.id).andExpect(status().isForbidden)

        assertThat(stored(catalogue.id)?.name).isEqualTo("Guarded Bank")
        assertThat(link(asset)).isEqualTo(catalogue.id)
    }

    @Test
    fun `should let an admin rename a shared institution`() {
        val admin = login("inst-admin-rename")
        val catalogue = shared("Admin Before")

        patchBody(asAdmin(admin), catalogue.id, """{"name":" Admin After "}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.name").value("Admin After"))
            .andExpect(jsonPath("$.data.shared").value(true))

        assertThat(stored(catalogue.id)?.name).isEqualTo("Admin After")
        assertThat(stored(catalogue.id)?.owner).isNull()
    }

    @Test
    fun `should clear only the asset links when an admin deletes a shared institution`() {
        val admin = login("inst-admin-delete")
        val user = login("inst-admin-delete-user")
        val catalogue = shared("Admin Closing Bank")
        val kept = shared("Admin Kept Bank")
        val linked = account(user, "INST-ADMIN-DEL", catalogue.id)
        val elsewhere = account(user, "INST-ADMIN-KEEP", kept.id)

        deleteBy(asAdmin(admin), catalogue.id).andExpect(status().isNoContent)

        assertThat(stored(catalogue.id)).isNull()
        assertThat(assetRepository.findById(linked.id)).isPresent()
        assertThat(link(linked)).isNull()
        assertThat(link(elsewhere)).isEqualTo(kept.id)
    }

    @Test
    fun `should rename an institution on patch`() {
        val user = login("inst-rename")
        val id = create(user, "Before")

        patchBody(asUser(user), id, """{"name":" After "}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(id))
            .andExpect(jsonPath("$.data.name").value("After"))

        assertThat(ownNames(user)).containsExactly("After")
    }

    @Test
    fun `should leave the name when a patch omits it`() {
        val user = login("inst-patch-empty")
        val id = create(user, "Unchanged")

        patchBody(asUser(user), id, "{}")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.name").value("Unchanged"))
    }

    @Test
    fun `should reject a patch to a blank name, one the owner already uses or a shared one`() {
        val user = login("inst-patch-bad")
        shared("Patch Shared Bank")
        create(user, "Taken")
        val id = create(user, "Mine")

        patchBody(asUser(user), id, """{"name":"taken"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), id, """{"name":"patch shared bank"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), id, """{"name":" "}""").andExpect(status().isBadRequest)

        assertThat(ownNames(user)).containsExactlyInAnyOrder("Mine", "Taken")
    }

    @Test
    fun `should hide another user's private institution from list, patch, delete and merge`() {
        val owner = login("inst-owner")
        val id = create(owner, "Private Bank")
        val intruder = login("inst-intruder")
        val own = create(intruder, "Intruder Bank")

        assertThat(names(intruder)).doesNotContain("Private Bank")
        patchBody(asUser(intruder), id, """{"name":"Stolen"}""").andExpect(status().isNotFound)
        deleteBy(asUser(intruder), id).andExpect(status().isNotFound)
        patchBody(asAdmin(intruder), id, """{"name":"Stolen"}""").andExpect(status().isNotFound)
        deleteBy(asAdmin(intruder), id).andExpect(status().isNotFound)
        merge(intruder, id, own).andExpect(status().isNotFound)

        assertThat(ownNames(owner)).containsExactly("Private Bank")
    }

    @Test
    fun `should delete an institution and clear the link on its assets`() {
        val user = login("inst-delete")
        val id = create(user, "Closing Bank")
        val asset = account(user, "INST-DEL-ACC", id)
        assertThat(link(asset)).isEqualTo(id)

        deleteBy(asUser(user), id).andExpect(status().isNoContent)

        assertThat(ownNames(user)).isEmpty()
        assertThat(link(asset)).isNull()
    }

    @Test
    fun `should merge the caller's institution into a shared one and delete the source`() {
        val user = login("inst-merge")
        val other = login("inst-merge-other")
        val source = create(user, "Merge Typed Bank")
        val target = shared("Merge Catalogue Bank")
        val moved = account(user, "INST-MERGE-1", source)
        val othersAsset = account(other, "INST-MERGE-2", target.id)

        merge(user, source, target.id)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(target.id))
            .andExpect(jsonPath("$.data.used").value(true))

        assertThat(link(moved)).isEqualTo(target.id)
        assertThat(link(othersAsset)).isEqualTo(target.id)
        assertThat(assetRepository.findAll().map { it.institutionId }).doesNotContain(source)
        assertThat(stored(source)).isNull()
        assertThat(stored(target.id)).isNotNull()
    }

    @Test
    fun `should merge one of the caller's institutions into another of theirs`() {
        val user = login("inst-merge-own")
        val source = create(user, "Merge Own From")
        val target = create(user, "Merge Own Into")
        val moved = account(user, "INST-MERGE-OWN", source)

        merge(user, source, target).andExpect(status().isOk)

        assertThat(link(moved)).isEqualTo(target)
        assertThat(ownNames(user)).containsExactly("Merge Own Into")
    }

    @Test
    fun `should not merge into another user's private institution`() {
        val victim = login("inst-merge-victim")
        val theirs = create(victim, "Victim Bank")
        val user = login("inst-merge-attacker")
        val source = create(user, "Attacker Bank")
        val asset = account(user, "INST-MERGE-ATTACK", source)

        merge(user, source, theirs).andExpect(status().isNotFound)

        assertThat(link(asset)).isEqualTo(source)
        assertThat(stored(source)).isNotNull()
    }

    @Test
    fun `should return 400 merging into itself and 404 merging a shared one away`() {
        val user = login("inst-merge-bad")
        val own = create(user, "Merge Self Bank")
        val catalogue = shared("Merge Shared Source")
        val asset = account(user, "INST-MERGE-SHARED", catalogue.id)

        merge(user, own, own).andExpect(status().isBadRequest)
        merge(user, catalogue.id, own).andExpect(status().isNotFound)
        postBody(asAdmin(user), "$INSTITUTIONS/${catalogue.id}/merge", """{"into":"$own"}""")
            .andExpect(status().isNotFound)

        assertThat(stored(own)).isNotNull()
        assertThat(stored(catalogue.id)).isNotNull()
        assertThat(link(asset)).isEqualTo(catalogue.id)
    }

    @Test
    fun `should reject a create without a country or with one that is not an ISO code`() {
        val user = login("inst-country-bad")

        postBody(asUser(user), INSTITUTIONS, """{"name":"No Country Bank"}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value("Institution country is required"))
        postName(user, "Bad Country Bank", "ZZ")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value("Institution country must be an ISO 3166 two-letter code"))
        postName(user, "Bad Country Bank", "SGP").andExpect(status().isBadRequest)
        postName(user, "Bad Country Bank", " ").andExpect(status().isBadRequest)

        assertThat(ownNames(user)).isEmpty()
    }

    @Test
    fun `should store the country upper-cased`() {
        val user = login("inst-country-case")

        val id = create(user, "Lower Country Bank", " sg ")

        assertThat(stored(id)?.countryCode).isEqualTo("SG")
        assertThat(row(list(asUser(user)), id)).containsEntry("country", "SG")
    }

    @Test
    fun `should create the same name in another country and return the one already in that country`() {
        val user = login("inst-country-dedupe")
        val catalogue = shared("Twin Shared Bank", "SG")
        val sg = create(user, "Twin Bank", "SG")

        val gb = create(user, "twin bank", "GB")
        postName(user, "TWIN BANK", "sg")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(sg))
        postName(user, "twin shared bank", "SG")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(catalogue.id))
        val ownGb = create(user, "Twin Shared Bank", "GB")

        assertThat(gb).isNotEqualTo(sg)
        assertThat(stored(gb)?.countryCode).isEqualTo("GB")
        assertThat(stored(ownGb)?.countryCode).isEqualTo("GB")
        assertThat(stored(ownGb)?.owner?.id).isEqualTo(user.id)
    }

    @Test
    fun `should give the caller's institution with no country the country a create names, not a twin`() {
        val user = login("inst-country-adopt")
        val legacy = institutionRepository.save(Institution(name = "Adopted Bank", owner = user))

        postName(user, "adopted bank", "SG")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(legacy.id))
            .andExpect(jsonPath("$.data.country").value("SG"))

        assertThat(stored(legacy.id)?.countryCode).isEqualTo("SG")
        assertThat(ownNames(user)).containsExactly("Adopted Bank")
    }

    @Test
    fun `should let an admin list the same shared name in two countries`() {
        val admin = login("inst-country-admin")
        val sg = shared("Twin Catalogue Bank", "SG")

        postShared(asAdmin(admin), "Twin Catalogue Bank", "GB").andExpect(status().isCreated)
        postShared(asAdmin(admin), "twin catalogue bank", "SG")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(sg.id))

        assertThat(
            institutionRepository.findAll().filter { it.name == "Twin Catalogue Bank" }.map { it.countryCode }
        ).containsExactlyInAnyOrder("SG", "GB")
    }

    @Test
    fun `should set a country on patch, and require one on an institution that has none`() {
        val user = login("inst-country-patch")
        val legacy = institutionRepository.save(Institution(name = "Legacy Bank", owner = user))
        val id = create(user, "Moving Bank", "SG")

        patchBody(asUser(user), legacy.id, """{"name":"Legacy Renamed"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), legacy.id, """{"country":"nz"}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.country").value("NZ"))
        patchBody(asUser(user), id, """{"country":"GB"}""").andExpect(status().isOk)
        patchBody(asUser(user), id, """{"country":"XX"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), id, """{"country":""}""").andExpect(status().isBadRequest)

        assertThat(stored(legacy.id)?.countryCode).isEqualTo("NZ")
        assertThat(stored(legacy.id)?.name).isEqualTo("Legacy Bank")
        assertThat(stored(id)?.countryCode).isEqualTo("GB")
    }

    @Test
    fun `should reject a patch that collides on name and country, and allow it in another country`() {
        val user = login("inst-country-collide")
        shared("Collide Shared Bank", "SG")
        create(user, "Collide Bank", "SG")
        val gb = create(user, "Collide Bank", "GB")
        val other = create(user, "Other Bank", "SG")

        patchBody(asUser(user), gb, """{"country":"SG"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), other, """{"name":"collide bank"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), other, """{"name":"collide shared bank"}""").andExpect(status().isBadRequest)
        patchBody(asUser(user), other, """{"name":"Collide Shared Bank","country":"AU"}""")
            .andExpect(status().isOk)

        assertThat(stored(gb)?.countryCode).isEqualTo("GB")
        assertThat(stored(other)?.name).isEqualTo("Collide Shared Bank")
        assertThat(stored(other)?.countryCode).isEqualTo("AU")
    }

    @Test
    fun `should list used first, then the named country, then other countries, then none`() {
        val user = login("inst-country-order")
        val used = create(user, "Zed Used Bank", "US")
        account(user, "INST-CTRY-USED", used)
        val sgB = create(user, "beta Bank", "SG")
        val sgA = shared("Alpha Bank", "SG")
        val us = create(user, "Aardvark Bank", "US")
        val gb = create(user, "Kilo Bank", "GB")
        val au = create(user, "Mike Bank", "AU")
        val none = shared("Aaa No Country Bank", null)
        val ours = listOf(used, sgB, sgA.id, us, gb, au, none.id)

        assertThat(ids(list(asUser(user), "SG"), ours))
            .containsExactly(used, sgA.id, sgB, au, gb, us, none.id)
        assertThat(ids(list(asUser(user), " sg "), ours))
            .containsExactly(used, sgA.id, sgB, au, gb, us, none.id)
        assertThat(ids(list(asUser(user)), ours))
            .containsExactly(used, au, gb, sgA.id, sgB, us, none.id)
        assertThat(row(list(asUser(user)), none.id)).containsEntry("country", null)
    }

    @Test
    fun `should return 400 ordering by a country that is not an ISO code`() {
        val user = login("inst-country-bad-order")

        listOf("ZZ", "SGP", "S", " ").forEach {
            mockMvc
                .perform(get(INSTITUTIONS).with(asUser(user)).param("country", it))
                .andExpect(status().isBadRequest)
        }
    }

    @Test
    fun `should return 403 when the token has neither the user nor the system authority`() {
        val user = login("inst-guard")

        mockMvc
            .perform(
                get(INSTITUTIONS)
                    .with(
                        jwt()
                            .jwt(mockAuthConfig.getUserToken(user))
                            .authorities(SimpleGrantedAuthority(AuthConstants.SCOPE_ADMIN))
                    )
            ).andExpect(status().isForbidden)
    }
}