package com.beancounter.agent.tools

import com.beancounter.agent.client.PositionClient
import com.beancounter.common.utils.DateUtils
import org.springframework.ai.tool.annotation.Tool
import org.springframework.ai.tool.annotation.ToolParam
import org.springframework.stereotype.Service

/**
 * Tools the LLM uses to retrieve portfolio positions and valuations.
 *
 * Derived analyses (largest holdings, top movers, performance commentary) are
 * intentionally NOT exposed as separate tools — the LLM can sort and filter
 * the position list itself once it has the data. Keeping the tool surface
 * narrow reduces prompt-token cost and tool-selection errors.
 *
 * Responses are scrubbed of absolute monetary amounts: only weight, xirr,
 * change %, and public price data reach the LLM, in a compact columnar
 * shape. See [ResponseScrubber] / [ScrubbedPositionResponse].
 */
@Service
class PositionTools(
    private val positionClient: PositionClient,
    private val scrubber: ResponseScrubber,
    private val dateUtils: DateUtils = DateUtils()
) {
    /**
     * svc-position resolves a literal date to the close *before* it, while `today` resolves to the
     * most recent close. An LLM handed `[Current date: 2026-08-14]` naturally passes that date
     * straight through and silently receives the prior session's price moves — the same holding
     * reads +2.9% in the briefing and -8.4% on screen. Collapse today's date back to `today` so
     * both paths value against the same close.
     */
    private fun normaliseAsAt(asAt: String): String {
        val requested = asAt.trim()
        return if (requested == dateUtils.today()) DateUtils.TODAY else requested
    }

    @Tool(description = POSITIONS_DESC)
    fun getPositions(
        @ToolParam(description = "Portfolio code as the user types it, e.g. 'TYLER'") portfolioCode: String,
        @ToolParam(description = ASAT_DESC) asAt: String = DateUtils.TODAY,
        @ToolParam(description = INCLUDE_CLOSED_DESC) includeClosed: Boolean = false
    ): ScrubbedPositionResponse =
        scrubber.scrub(
            positionClient.getPositionsByCode(portfolioCode, normaliseAsAt(asAt), includeValues = true),
            includeClosed = includeClosed
        )

    @Tool(description = POSITIONS_BY_ID_DESC)
    fun getPositionsByPortfolioId(
        @ToolParam(
            description =
                "Internal portfolio id (UUID-like, ~22 chars, e.g. 'WKN0stp6QIWhg8LdQti5-Q'). " +
                    "Required for managed/shared portfolios where the user is not the owner. " +
                    "Use this when the page context provides `portfolioId` instead of `portfolioCode`."
        ) portfolioId: String,
        @ToolParam(description = ASAT_DESC) asAt: String = DateUtils.TODAY,
        @ToolParam(description = INCLUDE_CLOSED_DESC) includeClosed: Boolean = false
    ): ScrubbedPositionResponse =
        scrubber.scrub(
            positionClient.getPositionsById(portfolioId, normaliseAsAt(asAt), includeValues = true),
            includeClosed = includeClosed
        )

    @Tool(description = POSITIONS_AGGREGATED_DESC)
    fun getAggregatedPositions(
        @ToolParam(
            description =
                "Comma-separated list of portfolio codes to aggregate, e.g. 'TYLER,PSE'. " +
                    "Empty string aggregates EVERY portfolio the user owns. " +
                    "Use this whenever the page context exposes `portfolioCodes` (plural). " +
                    "The response merges positions for the same asset across all listed " +
                    "portfolios — treat it as a single combined dataset and do NOT narrate " +
                    "per-portfolio breakdowns."
        ) portfolioCodes: String,
        @ToolParam(description = ASAT_DESC) asAt: String = DateUtils.TODAY,
        @ToolParam(description = INCLUDE_CLOSED_DESC) includeClosed: Boolean = false
    ): ScrubbedPositionResponse {
        val codes =
            portfolioCodes
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        return scrubber.scrub(
            positionClient.getAggregatedPositions(codes, normaliseAsAt(asAt), includeValues = true),
            includeClosed = includeClosed
        )
    }

    companion object {
        const val INCLUDE_CLOSED_DESC =
            "Default false: only open holdings are returned. Pass true ONLY when the user " +
                "explicitly asks about closed, sold, exited or historical holdings, or names " +
                "a holding that is missing from the open rows (re-call with true before " +
                "telling them they don't hold it). When true, a trailing `closed` boolean " +
                "column is appended — say which holdings are closed, and never count a " +
                "closed row towards current exposure, weight or allocation."

        const val ASAT_DESC =
            "Valuation date. Pass 'today' for the current valuation — never today's calendar " +
                "date, which values against the previous close. Use an explicit YYYY-MM-DD only " +
                "when the user asks about a past date."

        const val POSITIONS_DESC =
            "Get the positions for a portfolio identified by its code. " +
                "Response is columnar to minimise tokens: `cols` lists field names " +
                "in order; each entry of `rows` is an array of values aligned to " +
                "`cols` (rows[i][j] is the value of cols[j] for the i-th position). " +
                "No absolute dollar amounts are returned. Columns: " +
                "`assetCode`, `assetName`, `market` (public identifiers); " +
                "`priceClose` (public market price); " +
                "`changePercent` (today's price move, decimal — 0.012 = +1.2%); " +
                "`xirr` (money-weighted return, decimal; held a year or more it is a yearly rate, " +
                "0.12 = 12% p.a., held for less it is the return since opened, not annualised; " +
                "null when there is none); " +
                "`weight` (portfolio weight, decimal — 0.125 = 12.5%); " +
                "`category` (asset class, useful for grouping); " +
                "`opened` (ISO date YYYY-MM-DD the position was opened — use this " +
                "to age the holding before commenting on returns; a position " +
                "opened in the last few days will legitimately show near-zero " +
                "XIRR or change); " +
                "`lastTrade` (ISO date of the most recent transaction — useful " +
                "for detecting dormant holdings); " +
                "`lastDividend` (ISO date of the most recent dividend, or null " +
                "if the holding has never paid a dividend). " +
                "Closed (zero-quantity) positions are filtered out by default, " +
                "so every row represents an open holding and there is no " +
                "`closed` column unless `includeClosed=true` was passed. " +
                "The response also carries `portfolioCode`, `portfolioName`, " +
                "`baseCurrency`, `asAt`, `mixedCurrencies`, `overallIrr`, and " +
                "`dayChangePercent` (whole book's move today, decimal; null when " +
                "no position moved). Quote it; do not recompute it from rows. " +
                "Show ratios as percentages when discussing performance. " +
                "Never invent or request dollar amounts, ROI, dividend yield, or " +
                "trade currency — they are not available in this tool."
        const val POSITIONS_BY_ID_DESC =
            "Same response shape as getPositions, but resolves the portfolio by " +
                "its internal id rather than its code. Prefer this tool whenever " +
                "the page context exposes `portfolioId` (managed/shared portfolios). " +
                "The by-code tool 404s for shared portfolios because portfolio " +
                "code is unique only within an owner."
        const val POSITIONS_AGGREGATED_DESC =
            "Get a SINGLE merged position dataset across the listed portfolios. " +
                "Same shape as getPositions; `weight` is each asset's share of the " +
                "combined value. Use this tool whenever the page " +
                "context carries `portfolioCodes` (plural); never loop getPositions " +
                "per code and stitch the results yourself. The response represents " +
                "ONE combined portfolio — do not narrate per-portfolio breakdowns."
    }
}