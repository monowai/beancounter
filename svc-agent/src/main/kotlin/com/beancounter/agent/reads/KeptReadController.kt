package com.beancounter.agent.reads

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.config.AgentScopeAuthorizer
import com.beancounter.agent.conversation.ConversationOwner
import com.beancounter.agent.screenshot.ScreenshotController
import com.beancounter.agent.screenshot.ScreenshotReader
import com.beancounter.agent.statement.SpendCategory
import com.beancounter.agent.statement.StatementController
import com.beancounter.agent.statement.StatementRead
import com.beancounter.agent.statement.StatementReads
import com.beancounter.agent.vision.Admitted
import com.beancounter.agent.vision.ReadGate
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

/**
 * Statement and screenshot reads that survive the caller going away. The file is checked as
 * the synchronous read checks it, and refused the same way, before the model is asked; then
 * the read is kept and answered with its id at once (202), and runs on in the server. The
 * caller fetches the outcome by id later: the same status and body the synchronous read
 * would have answered with. A bank account statement is read only this way.
 */
@RestController
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
@RequestMapping("/agent/reads")
class KeptReadController(
    private val statements: StatementReads,
    private val screenshotReader: ScreenshotReader,
    private val gate: ReadGate,
    private val reads: KeptReads,
    private val owner: ConversationOwner
) {
    @PostMapping("/statement", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun statement(
        @RequestPart("file") file: MultipartFile,
        @RequestPart("categories", required = false) categories: List<SpendCategory>? = null,
        @RequestParam("consent", defaultValue = "false") consent: Boolean = false
    ): ResponseEntity<String> = keptStatement(file, consent, categories.orEmpty(), statements.card)

    @PostMapping("/bank-statement", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun bankStatement(
        @RequestPart("file") file: MultipartFile,
        @RequestPart("categories", required = false) categories: List<SpendCategory>? = null,
        @RequestParam("consent", defaultValue = "false") consent: Boolean = false
    ): ResponseEntity<String> = keptStatement(file, consent, categories.orEmpty(), statements.bank)

    @PostMapping("/screenshot", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun screenshot(
        @RequestPart("file") file: MultipartFile
    ): ResponseEntity<String> {
        val admitted = gate.admit(file)
        val screenshot = ScreenshotController.screenshotOf(admitted.bytes)
        return kept(ScreenshotController.SUBJECT, admitted.meter) { screenshotReader.read(screenshot) }
    }

    private fun keptStatement(
        file: MultipartFile,
        consent: Boolean,
        categories: List<SpendCategory>,
        statement: StatementRead<*>
    ): ResponseEntity<String> {
        val admitted = gate.admit(file)
        val document =
            gate.refusing(StatementController.SUBJECT) {
                StatementController.documentOf(admitted.bytes, consent, statement.kind)
            }
        return kept(StatementController.SUBJECT, admitted.meter) { statement.read(document, categories) }
    }

    /**
     * Keeps [read], counted against [meter] as the synchronous read counts it. Takes no more of the
     * upload than that: the read runs on after the request, and would hold the file until it ends.
     */
    private fun kept(
        subject: String,
        meter: String?,
        read: () -> Any
    ): ResponseEntity<String> {
        val ownerId = meter ?: owner.id()
        val id = reads.start(ownerId, subject) { gate.answer(subject, meter, read) }
        return answered(reads.pending(id))
    }
}

/**
 * A kept read's outcome, for its owner only: pending (202), or the status and body the
 * synchronous read would have answered with. Another owner's read is not found.
 */
@RestController
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
@RequestMapping("/agent/reads")
class KeptReadOutcomeController(
    private val reads: KeptReads,
    private val owner: ConversationOwner,
    private val scopeAuthorizer: AgentScopeAuthorizer
) {
    @GetMapping("/{id}")
    fun outcome(
        @PathVariable id: String
    ): ResponseEntity<String> {
        scopeAuthorizer.authorize()
        return answered(reads.find(owner.id(), id) ?: throw notFound())
    }

    @DeleteMapping("/{id}")
    fun delete(
        @PathVariable id: String
    ): ResponseEntity<Void> {
        scopeAuthorizer.authorize()
        if (!reads.delete(owner.id(), id)) throw notFound()
        return ResponseEntity.noContent().build()
    }

    private fun notFound() = ResponseStatusException(HttpStatus.NOT_FOUND, "No such read")
}

internal fun answered(outcome: ReadOutcome): ResponseEntity<String> =
    ResponseEntity.status(outcome.status).contentType(MediaType.APPLICATION_JSON).body(outcome.body)