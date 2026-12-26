package com.beancounter.marketdata.cash.statement

import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Previews what recording a bank account statement would do, and records the lines the user confirms. */
@RestController
@RequestMapping("/cash/statements")
@PreAuthorize(AuthConstants.USER_OR_SYSTEM)
class AccountStatementController(
    private val accountStatementService: AccountStatementService,
    private val statementCommitService: StatementCommitService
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
}