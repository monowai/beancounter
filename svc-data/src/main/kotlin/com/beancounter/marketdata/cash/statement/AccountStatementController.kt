package com.beancounter.marketdata.cash.statement

import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Previews what recording a bank account statement would do, records the
 * lines the user confirms, and sets or removes what a statement keeps in its account in place of them.
 */
@RestController
@RequestMapping("/cash/statements")
@PreAuthorize(AuthConstants.USER_OR_SYSTEM)
class AccountStatementController(
    private val accountStatementService: AccountStatementService,
    private val statementCommitService: StatementCommitService,
    private val statementEntriesService: StatementEntriesService
) {
    @PostMapping("/preview")
    @Operation(
        summary = "Match a bank statement's lines to a cash account",
        description = "Says for each line whether it is new, settles a proposed entry or is recorded. Writes nothing."
    )
    fun preview(
        @RequestBody shown: ShownStatement
    ): StatementPreviewResponse = StatementPreviewResponse(accountStatementService.preview(shown))

    @PostMapping("/commit")
    @Operation(
        summary = "Record the confirmed lines of a bank statement",
        description = "Settles or posts each line, all or nothing. 400 when already recorded or in another currency."
    )
    fun commit(
        @RequestBody confirmed: ConfirmedStatement
    ): StatementCommitResponse = StatementCommitResponse(statementCommitService.commit(confirmed))

    @PutMapping("/{statementId}")
    @Operation(
        summary = "Set a statement's closing balance and expenses in its account",
        description = "Takes the place of the entries it had, and of the lines its uploads posted. All or nothing."
    )
    fun set(
        @PathVariable statementId: String,
        @RequestBody closing: StatementClosing
    ): StatementEntriesResponse = StatementEntriesResponse(statementEntriesService.set(statementId, closing))

    @DeleteMapping("/{statementId}")
    @Operation(summary = "Remove a statement's closing balance and expenses from its account")
    fun remove(
        @PathVariable statementId: String
    ): StatementEntriesResponse = StatementEntriesResponse(statementEntriesService.remove(statementId))
}