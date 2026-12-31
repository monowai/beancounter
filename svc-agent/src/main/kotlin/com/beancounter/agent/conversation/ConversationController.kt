package com.beancounter.agent.conversation

import com.beancounter.agent.conversation.Utterance.Companion.ROLE_ASSISTANT
import com.beancounter.agent.conversation.Utterance.Companion.ROLE_USER
import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * The caller's saved agent conversations. Turns are written by the query
 * endpoints when a request carries a `conversationId`; this surface lists,
 * reads, renames and deletes them. A client can also create one already
 * holding an exchange that happened statelessly (a Quick Analysis the user
 * then followed up on) by posting seed turns; the seeded answer earns the
 * same generated title a live first answer would.
 */
@RestController
@RequestMapping("/agent/conversations")
@Tag(name = "Conversations", description = "Saved agent chat history")
class ConversationController(
    private val admin: ConversationAdmin,
    private val turnLog: TurnLog,
    private val owner: ConversationOwner,
    private val titler: ConversationTitler
) {
    private companion object {
        const val MAX_PAGE_SIZE = 100
        const val MAX_SEED_TURNS = 50
        const val MAX_SUBJECT_CHARS = 512
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary =
            "Start a conversation, empty or seeded with prior turns (max 50); it is listed once it holds a turn, " +
                "unless hidden: a hidden conversation is never listed or titled and is read only by id. " +
                "With a subject, returns the caller's conversation for it, starting one if there is none"
    )
    fun create(
        @RequestBody(required = false) request: CreateConversationRequest?
    ): ConversationSummaryResponse {
        val turns = request?.turns.orEmpty()
        validate(turns)
        val ownerId = owner.id()
        request?.subject?.let { subject ->
            require(subject.isNotBlank()) { "Subject cannot be blank" }
            require(subject.length <= MAX_SUBJECT_CHARS) { "Subject is longer than $MAX_SUBJECT_CHARS characters" }
            require(turns.isEmpty()) { "A subject's conversation cannot be seeded" }
            require(!request.hidden) { "A subject's conversation cannot be hidden" }
            return admin.findOrCreate(ownerId, subject).let {
                ConversationSummaryResponse(
                    ConversationSummary(it.id, it.title, it.createdAt, it.updatedAt, it.kind)
                )
            }
        }
        val hidden = request?.hidden == true
        val conversation = admin.create(ownerId, hidden)
        if (turns.isNotEmpty()) seed(ownerId, conversation.id, turns, hidden)
        return ConversationSummaryResponse(
            ConversationSummary(
                conversation.id,
                if (turns.isEmpty()) conversation.title else turnLog.titleOf(ownerId, conversation.id),
                conversation.createdAt,
                conversation.updatedAt,
                conversation.kind
            )
        )
    }

    private fun validate(turns: List<SeedTurn>) {
        require(turns.size <= MAX_SEED_TURNS) { "A conversation can be seeded with at most $MAX_SEED_TURNS turns" }
        turns.forEach {
            require(it.role == ROLE_USER || it.role == ROLE_ASSISTANT) { "Seed turn role must be user or assistant" }
            require(it.content.isNotBlank()) { "Seed turn content cannot be blank" }
        }
    }

    /** Store [turns] in order, then title the conversation as a live first answer would, unless it is [hidden]. */
    private fun seed(
        ownerId: String,
        id: String,
        turns: List<SeedTurn>,
        hidden: Boolean
    ) {
        turns.forEach {
            if (it.role == ROLE_USER) {
                turnLog.appendUser(ownerId, id, Question(it.content, it.deepThink, it.label))
            } else {
                turnLog.appendAssistant(ownerId, id, it.content, null)
            }
        }
        if (hidden) return
        val answer = turns.lastOrNull { it.role == ROLE_ASSISTANT } ?: return
        val questions = turns.filter { it.role == ROLE_USER }.map { it.label ?: it.content }
        titler.suggest(ownerId, id, TitleSeed(turnLog.titleOf(ownerId, id), questions), answer.content)
    }

    @GetMapping
    @Operation(summary = "The caller's conversations, most recently active first")
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "30") size: Int
    ): ConversationsResponse =
        ConversationsResponse(admin.list(owner.id(), page.coerceAtLeast(0), size.coerceIn(1, MAX_PAGE_SIZE)))

    @GetMapping("/{id}")
    @Operation(summary = "One conversation with its turns, oldest first")
    fun get(
        @PathVariable id: String
    ): ConversationResponse = ConversationResponse(admin.get(owner.id(), id))

    @PatchMapping("/{id}")
    @Operation(summary = "Rename a conversation")
    fun rename(
        @PathVariable id: String,
        @RequestBody request: RenameConversationRequest
    ): ConversationResponse {
        val ownerId = owner.id()
        admin.rename(ownerId, id, request.title)
        return ConversationResponse(admin.get(ownerId, id))
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete a conversation and its turns")
    fun delete(
        @PathVariable id: String
    ) = admin.delete(owner.id(), id)

    @DeleteMapping
    @Operation(summary = "Delete all of the caller's conversations (offboarding)")
    fun deleteAll(): DeletedConversationsResponse = DeletedConversationsResponse(admin.deleteAll(owner.id()))

    @DeleteMapping("/users/{systemUserId}")
    @PreAuthorize("hasAuthority('${AuthConstants.SCOPE_ADMIN}')")
    @Operation(summary = "Delete all of a user's conversations, offboarding them (admin)")
    fun deleteAllOf(
        @PathVariable systemUserId: String
    ): DeletedConversationsResponse = DeletedConversationsResponse(admin.deleteAll(systemUserId))
}

/** One turn to seed; [label] and [deepThink] only apply to a user turn. */
data class SeedTurn(
    val role: String,
    val content: String,
    val label: String? = null,
    val deepThink: Boolean = false
)

data class CreateConversationRequest(
    val turns: List<SeedTurn> = emptyList(),
    /** Kept out of the list, read only by id: a one-off answer a client fetches once and deletes. */
    val hidden: Boolean = false,
    /** Find or start the one conversation about this, keyed by the client. */
    val subject: String? = null
)

data class RenameConversationRequest(
    val title: String
)

data class ConversationSummaryResponse(
    val data: ConversationSummary
)

data class ConversationsResponse(
    val data: List<ConversationSummary>
)

data class ConversationResponse(
    val data: ConversationDetail
)

data class DeletedConversationsResponse(
    val deleted: Int
)