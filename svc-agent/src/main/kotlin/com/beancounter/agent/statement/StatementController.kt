package com.beancounter.agent.statement

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.vision.ReadGate
import com.beancounter.agent.vision.ReadRefusal
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

/**
 * Reads an uploaded credit card statement, a PDF, an image of a page or an [UnbilledCsv], into a proposal,
 * and puts its lines in the caller's [SpendCategory]s when the request names them (a JSON
 * part `categories`), all in one turn. It writes nothing: the caller checks the lines against
 * the printed totals and its user confirms them. Who may, and when it counts, is the
 * [ReadGate]'s to say.
 *
 * A page of text reaches the model scrubbed of the card holder's name, address and card
 * number. A scan or a photo cannot be, so it is sent only when the request consents
 * (`consent=true`): the user has redacted it and knows it goes to the model's provider.
 * Without consent it is refused with [IMAGE_CONSENT] before anything is sent or counted.
 */
@RestController
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
@RequestMapping("/agent/statement")
class StatementController(
    private val statements: StatementReads,
    private val gate: ReadGate
) {
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun read(
        @RequestPart("file") file: MultipartFile,
        @RequestPart("categories", required = false) categories: List<SpendCategory>? = null,
        @RequestParam("consent", defaultValue = "false") consent: Boolean = false
    ): StatementProposal =
        gate.read(SUBJECT, file) { bytes ->
            statements.card.read(documentOf(bytes, consent, statements.card.kind), categories.orEmpty())
        }

    companion object {
        /** What is read, as the outage message names it. */
        const val SUBJECT = "statement"

        /**
         * The uploaded [bytes] as a statement: refused when they are neither a PDF, an
         * image nor an [UnbilledCsv], or an image the request has not [consent]ed to send whole.
         */
        fun documentOf(
            bytes: ByteArray,
            consent: Boolean,
            kind: StatementKind
        ): StatementDocument =
            try {
                StatementDocument.of(bytes, consent, kind)
            } catch (e: ImageConsentRequiredException) {
                throw ReadRefusal(HttpStatus.UNPROCESSABLE_CONTENT, IMAGE_CONSENT, e.message.orEmpty(), e)
            } ?: throw ResponseStatusException(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "Upload the statement as a PDF, an image of a page, or a DBS card's transactions as CSV"
            )

        /** The statement is an image, sent whole, and the request has not consented to that. */
        const val IMAGE_CONSENT = "image-consent-required"
    }
}