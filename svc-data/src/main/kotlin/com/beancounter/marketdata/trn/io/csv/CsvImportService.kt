package com.beancounter.marketdata.trn.io.csv

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.input.ImportFormat
import com.beancounter.common.input.TrustedTrnImportRequest
import com.beancounter.common.model.Portfolio
import com.beancounter.common.utils.DateUtils
import com.beancounter.marketdata.broker.BrokerService
import com.beancounter.marketdata.portfolio.PortfolioAccessControl
import com.beancounter.marketdata.portfolio.PortfolioService
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.io.TrnImportService
import com.beancounter.marketdata.trn.io.TrnIoDefinition.Columns
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.DateTimeException
import java.time.LocalDate

/**
 * A user's transaction CSV over HTTP, for a client that cannot reach the CSV queue: svc-data
 * maps the rows, as bc-view does in the browser, and records them through the same row import
 * the queue's consumer uses ([TrnImportService.fromCsvImport]), so settlement and cash behave
 * alike. A row whose caller reference is already recorded in the portfolio is updated, not
 * added again.
 *
 * Recording is all or nothing: every row without a problem is written in one transaction, and
 * a row the import refuses rolls back the rows before it. The transaction also covers creating
 * any listing new to Beancounter, which [MAX_ROWS] bounds.
 */
@Service
class CsvImportService(
    private val portfolioService: PortfolioService,
    private val accessControl: PortfolioAccessControl,
    private val systemUserService: SystemUserService,
    private val brokerService: BrokerService,
    private val trnImportService: TrnImportService
) {
    /** Previews [request]'s rows, and records them when it asks to. */
    @Transactional
    fun import(request: CsvImportRequest): CsvImportResult {
        checkSize(request)
        val portfolio = writablePortfolio(request.portfolioId)
        val preview = preview(request)
        if (!request.record) return preview
        refuseUnready(preview, request.dateFormatConfirmed)
        val ready = preview.rows.mapNotNull { row -> row.row?.let { row.index to it } }
        refuseOthersBrokers(ready.map { (_, row) -> row })
        ready.forEach { (index, row) -> record(portfolio, index, row) }
        return preview.copy(recorded = ready.size)
    }

    private fun writablePortfolio(portfolioId: String): Portfolio {
        val portfolio = portfolioService.find(portfolioId)
        if (!accessControl.canWrite(portfolio)) {
            throw ForbiddenException("You cannot change portfolio ${portfolio.code}")
        }
        return portfolio
    }

    private fun checkSize(request: CsvImportRequest) {
        val widest = (request.rows.map { it.size } + request.headers.size).max()
        val text = request.headers.sumOf { it.length } + request.rows.sumOf { row -> row.sumOf { it.length } }
        val refusal =
            when {
                request.rows.size > MAX_ROWS -> "A file holds at most $MAX_ROWS rows, not ${request.rows.size}"
                widest > MAX_COLUMNS -> "A file holds at most $MAX_COLUMNS columns"
                text > MAX_TEXT -> "A file holds at most $MAX_TEXT characters"
                else -> null
            }
        refusal?.let { throw BusinessException(it) }
    }

    private fun preview(request: CsvImportRequest): CsvImportResult {
        val headers = request.headers.map { it.trim() }
        // As bc-view reads a file: blank lines and # comment lines are not rows.
        val kept =
            request.rows.withIndex().filter { (_, row) ->
                row.any { it.isNotBlank() } && row.firstOrNull()?.startsWith("#") != true
            }
        val brokerId = request.brokerId.orEmpty()
        if (CsvRowMapping.isBeancounterHeader(headers)) {
            return CsvImportResult(
                rows =
                    kept.map { (index, row) ->
                        val read = CsvRowMapping.beancounterRow(row, brokerId)
                        CsvImportRow(index, read.values.takeIf { read.problems.isEmpty() }, read.problems)
                    },
                dateFormat = DateCheck(null, DateStatus.NONE),
                missing = emptyList()
            )
        }
        val mapping =
            request.mapping
                ?: throw BusinessException("The file is not in Beancounter's format: send how its columns map")
        CsvRowMapping.check(mapping, headers.size)
        val dateAt = mapping.columns.indexOf(Columns.Date.name)
        val evidence =
            CsvDates.inferDateFormat(
                if (dateAt <
                    0
                ) {
                    emptyList()
                } else {
                    kept.map { it.value.getOrElse(dateAt) { "" } }
                }
            )
        // The format the dates prove, unless the user chose another.
        val effective =
            if (evidence is DateEvidence.Proven && !request.dateFormatConfirmed) {
                mapping.copy(dateFormat = evidence.format)
            } else {
                mapping
            }
        val today = LocalDate.now(DateUtils.EARLIEST_ZONE)
        val mapped = CsvRowMapping.applyMapping(kept.map { it.value }, effective, MappingContext(brokerId, today))
        return CsvImportResult(
            rows =
                kept.zip(mapped).map { (source, row) ->
                    CsvImportRow(source.index, row.values.takeIf { row.problems.isEmpty() }, row.problems)
                },
            dateFormat = dateCheck(evidence),
            missing = CsvRowMapping.missingRequired(mapping).map { it.name }
        )
    }

    private fun dateCheck(evidence: DateEvidence): DateCheck =
        when (evidence) {
            is DateEvidence.Proven -> DateCheck(evidence.format, DateStatus.PROVEN)
            DateEvidence.Ambiguous -> DateCheck(null, DateStatus.AMBIGUOUS)
            is DateEvidence.Conflict -> DateCheck(null, DateStatus.CONFLICT)
            DateEvidence.None -> DateCheck(null, DateStatus.NONE)
        }

    private fun refuseUnready(
        preview: CsvImportResult,
        dateFormatConfirmed: Boolean
    ) {
        val status = preview.dateFormat.status
        val refusal =
            when {
                preview.missing.isNotEmpty() -> {
                    "Map ${preview.missing.joinToString(", ")} before recording"
                }
                status == DateStatus.CONFLICT -> {
                    "The dates contradict each other: some are day-first and some month-first"
                }
                status == DateStatus.AMBIGUOUS && !dateFormatConfirmed -> {
                    "Confirm the date format: every date fits day-first and month-first"
                }
                else -> {
                    null
                }
            }
        refusal?.let { throw BusinessException(it) }
    }

    /** The import resolves a broker id without asking whose it is (#1330), so check each here. */
    private fun refuseOthersBrokers(rows: List<List<String>>) {
        val brokerIds = rows.mapNotNull { it.getOrNull(Columns.Broker.ordinal)?.trim()?.ifEmpty { null } }.distinct()
        if (brokerIds.isEmpty()) return
        val owner = systemUserService.getOrThrow()
        brokerIds.forEach { id ->
            brokerService.findById(id, owner).orElseThrow { NotFoundException("Broker not found: $id") }
        }
    }

    /** One row through the queue's import; a refusal names the row and rolls back every row. */
    private fun record(
        portfolio: Portfolio,
        index: Int,
        row: List<String>
    ) {
        val request = TrustedTrnImportRequest(portfolio, ImportFormat.BC, row = row)
        runCatching { trnImportService.fromCsvImport(request) }
            .onFailure { e -> throw if (isRowFault(e)) BusinessException("Row ${index + 1}: ${e.message}", e) else e }
    }

    /**
     * What the import throws for a row it cannot read: a bad value, or a market or asset
     * that does not exist. Anything else is not the row's fault and is passed on as it is.
     */
    private fun isRowFault(e: Throwable): Boolean =
        e is BusinessException || e is NotFoundException || e is IllegalArgumentException || e is DateTimeException

    companion object {
        /** The most rows one request previews or records; all of them are recorded in one transaction. */
        const val MAX_ROWS = 5_000

        /** Wider than Beancounter's own format, with room for a broker's extra columns. */
        const val MAX_COLUMNS = 100

        /** Characters across every cell: about 2 MiB of ASCII. */
        const val MAX_TEXT = 2 * 1024 * 1024
    }
}