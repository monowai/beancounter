package com.beancounter.marketdata.trn.io.csv

import com.beancounter.auth.model.AuthConstants
import io.swagger.v3.oas.annotations.Operation
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** A user's transaction CSV, in any layout, previewed and recorded over HTTP. */
@RestController
@RequestMapping("/trns/import")
@PreAuthorize(AuthConstants.USER_OR_SYSTEM)
class CsvImportController(
    private val csvImportService: CsvImportService
) {
    @PostMapping(
        "/csv",
        produces = [MediaType.APPLICATION_JSON_VALUE],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Preview or record a transaction CSV",
        description = """
            Maps each row onto Beancounter's columns and reports what stops it.
            With record=true, records every row without a problem, all or nothing.
            A row recorded before, by its batch and caller id, is updated, not added again.
        """
    )
    fun csv(
        @RequestBody request: CsvImportRequest
    ): CsvImportResponse = CsvImportResponse(csvImportService.import(request))
}