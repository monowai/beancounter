package com.beancounter.event.corporate

import com.beancounter.auth.client.LoginService
import com.beancounter.auth.client.asService
import com.beancounter.auth.model.AuthConstants
import com.beancounter.client.services.PortfolioServiceClient
import com.beancounter.common.event.CorporateEvent
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.utils.DateUtils
import com.beancounter.event.distribution.EventDistribution
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.CrossOrigin
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * Stored corporate events: read, create, delete, and reprocess a single event into
 * transactions for the portfolios that held the asset on its record date.
 */
@RestController
@RequestMapping
@CrossOrigin
@PreAuthorize(
    "hasAnyAuthority('" + AuthConstants.SCOPE_USER + "', '" + AuthConstants.SCOPE_SYSTEM + "')"
)
@Tag(
    name = "Corporate Events",
    description = "Endpoints for managing corporate actions (dividends, splits) and generating transactions"
)
class CorporateEventController(
    private val eventStore: CorporateEventStore,
    private val eventDistribution: EventDistribution,
    private val dateUtils: DateUtils,
    private val portfolioService: PortfolioServiceClient,
    private val loginService: LoginService
) {
    @GetMapping(
        value = ["/{eventId}"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Get a specific corporate event by ID",
        description = """
            Retrieves a single corporate event by its unique identifier.

            Use this to:
            * Get details of a specific corporate event
            * Verify event information
            * Retrieve event for processing
        """
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "Corporate event retrieved successfully"
            ),
            ApiResponse(
                responseCode = "404",
                description = "Event not found"
            )
        ]
    )
    fun getEvent(
        @Parameter(
            description = "Unique identifier of the corporate event",
            example = "event-123"
        )
        @PathVariable eventId: String
    ): CorporateEventResponse = eventStore[eventId]

    @PreAuthorize(
        "${AuthConstants.ADMIN_OR_SYSTEM} or (#portfolioId != null and hasAuthority('${AuthConstants.SCOPE_USER}'))"
    )
    @PostMapping(
        value = ["/{eventId}"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Reprocess a corporate event",
        description = """
            Retrieves a corporate event by ID and reprocesses it to generate transactions.
            This endpoint:

            * Finds the event by its unique identifier
            * Generates a proposed dividend or split transaction for each portfolio that
              held the asset on the record date, or for the given portfolio only, sent once
              the work commits
            * Runs synchronously and returns the event once distribution has finished

            Use this to reprocess events that may have failed or need to be regenerated. Without a
            portfolio it reaches every holder, and is for an administrator or a service.
        """
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "Event reprocessed"
            ),
            ApiResponse(
                responseCode = "400",
                description = "Malformed payDate"
            ),
            ApiResponse(
                responseCode = "404",
                description = "Event not found"
            )
        ]
    )
    fun reprocessEvent(
        @Parameter(
            description = "Unique identifier of the corporate event to reprocess",
            example = "event-123"
        )
        @PathVariable eventId: String,
        @Parameter(
            description =
                "Optional override pay date (YYYY-MM-DD). " +
                    "If provided, bypasses the default recordDate + 18 days calculation",
            example = "2024-12-10"
        )
        @RequestParam(required = false) payDate: String? = null,
        @Parameter(
            description =
                "Portfolio to create the transaction in, one the caller can change. An administrator or a " +
                    "service may leave it out, for every portfolio that held the asset",
            example = "portfolio-123"
        )
        @RequestParam(required = false) portfolioId: String? = null
    ): CorporateEventResponse {
        val event = eventStore[eventId]
        val overridePayDate = payDate?.let { dateUtils.getDate(it).toString() }
        if (portfolioId == null) {
            // As the service: bc-data names only the holders its caller may see.
            loginService.asService { eventDistribution.processEvent(event.data, overridePayDate) }
        } else {
            // Resolved with the caller's token, so a portfolio they cannot change is refused.
            val portfolio = portfolioService.getWritablePortfolio(portfolioId)
            eventDistribution.processEvent(event.data, overridePayDate, portfolio.id)
        }
        return event
    }

    @GetMapping(
        value = ["/asset/{assetId}"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Get all corporate events for a specific asset",
        description = """
            Retrieves all stored corporate events (dividends, splits) for a specific asset.
            Returns events ordered by payment date (most recent first).

            This is useful for:
            * Analyzing dividend history for an asset
            * Checking split events
            * Auditing corporate actions
        """
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "Corporate events retrieved successfully"
            ),
            ApiResponse(
                responseCode = "404",
                description = "Asset not found or no events exist"
            )
        ]
    )
    fun getAssetEvents(
        @Parameter(
            description = "Asset identifier (e.g., ticker symbol)",
            example = "AAPL"
        )
        @PathVariable assetId: String
    ): CorporateEventResponses = eventStore.getAssetEvents(assetId)

    @PreAuthorize(AuthConstants.ADMIN_OR_SYSTEM)
    @DeleteMapping(
        value = ["/asset/{assetId}"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Delete all corporate events for a specific asset",
        description = """
            Deletes all stored corporate events for a specific asset.
            Use this to clean up incorrect events (e.g., wrong-company data from symbol collisions).
            For an administrator or a service.
        """
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "Events deleted successfully"
            )
        ]
    )
    fun deleteAssetEvents(
        @Parameter(
            description = "Asset identifier",
            example = "GNE-NZX"
        )
        @PathVariable assetId: String
    ): Map<String, Any> {
        val count = eventStore.deleteForAsset(assetId)
        return mapOf(
            "assetId" to assetId,
            "deleted" to count
        )
    }

    @PreAuthorize(AuthConstants.ADMIN_OR_SYSTEM)
    @PostMapping(
        value = ["/events"],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create a corporate event",
        description = """
            Creates a new corporate event (dividend, split) directly.
            The event is saved idempotently - if an event already exists for the same
            asset and record date, the existing event is returned.

            Events come from the data feeds: this is for an administrator or a service.
        """
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "201",
                description = "Event created or already exists"
            )
        ]
    )
    fun createEvent(
        @RequestBody event: CorporateEvent
    ): CorporateEventResponse = CorporateEventResponse(eventStore.save(event))

    @GetMapping(
        value = ["/events/{assetId}"],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Get corporate events for an asset",
        description = """
            Retrieves corporate events for a specific asset, optionally filtered by date range.
            Supply both fromDate and toDate to filter by record date, or neither to return
            all events for the asset. Supplying only one is rejected with 400.

            Use this for:
            * Analyzing events in a specific time period
            * Generating reports for specific dates
            * Auditing corporate actions within a timeframe
        """
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "Corporate events retrieved successfully",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_JSON_VALUE,
                        examples = [
                            ExampleObject(
                                name = "Sample Response",
                                value = """
                                {
                                  "data": [
                                    {
                                      "id": "event-123",
                                      "assetId": "AAPL",
                                      "trnType": "DIVI",
                                      "recordDate": "2024-01-15",
                                      "payDate": "2024-02-01",
                                      "rate": 0.24
                                    }
                                  ]
                                }
                                """
                            )
                        ]
                    )
                ]
            ),
            ApiResponse(
                responseCode = "400",
                description = "Invalid date format, or only one of fromDate and toDate supplied"
            )
        ]
    )
    fun getEvents(
        @Parameter(
            description = "Asset identifier (e.g., ticker symbol)",
            example = "AAPL"
        )
        @PathVariable assetId: String,
        @Parameter(
            description = "Start date for filtering events (YYYY-MM-DD format, optional)",
            example = "2024-01-01"
        )
        @RequestParam(required = false) fromDate: String? = null,
        @Parameter(
            description = "End date for filtering events (YYYY-MM-DD format, optional)",
            example = "2024-01-31"
        )
        @RequestParam(required = false) toDate: String? = null
    ): CorporateEventResponses {
        if (fromDate.isNullOrBlank() && toDate.isNullOrBlank()) {
            return eventStore.getAssetEvents(assetId)
        }
        if (fromDate.isNullOrBlank() || toDate.isNullOrBlank()) {
            throw BusinessException("fromDate and toDate must be supplied together")
        }
        val start = dateUtils.getDate(fromDate)
        val end = dateUtils.getDate(toDate)
        if (start.isAfter(end)) {
            throw BusinessException("fromDate $fromDate is after toDate $toDate")
        }
        return CorporateEventResponses(eventStore.findInRange(assetId, start, end))
    }
}