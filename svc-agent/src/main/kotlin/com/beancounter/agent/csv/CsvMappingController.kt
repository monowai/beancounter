package com.beancounter.agent.csv

import com.beancounter.agent.AgentProvider
import com.beancounter.agent.config.AgentScopeAuthorizer
import com.beancounter.agent.vision.ReadGate
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Suggests how a transaction CSV in any layout maps onto Beancounter's columns, for every
 * client. The caller sends the header row and a few sample rows, never the file. Admitted as
 * a read is ([ReadGate.admit]: agent scope, confirmed email, not disabled, a turn left this
 * week) but not counted against the quota: it is one small text call, and the caller's user
 * checks the mapping before anything is imported.
 */
@RestController
@ConditionalOnProperty(name = [AgentProvider.PROPERTY], havingValue = AgentProvider.DEEPSEEK, matchIfMissing = true)
@RequestMapping("/agent/csv-mapping")
class CsvMappingController(
    private val suggester: CsvMappingSuggester,
    private val scopeAuthorizer: AgentScopeAuthorizer,
    private val readGate: ReadGate
) {
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun suggest(
        @RequestBody request: CsvMappingRequest
    ): CsvMappingResponse {
        scopeAuthorizer.authorize()
        readGate.admit()
        return CsvMappingResponse(suggester.suggest(request))
    }
}