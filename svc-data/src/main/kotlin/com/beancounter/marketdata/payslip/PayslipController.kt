package com.beancounter.marketdata.payslip

import com.beancounter.auth.model.AuthConstants
import com.beancounter.common.utils.DateUtils
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.CrossOrigin
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/**
 * Payslip history: each payslip is read, amended, settled and deleted as one unit, keyed by its
 * batch and pay date. Its owner alone reaches it: no share of the portfolio and no service token does.
 * The recurring schedule lives under /payslips/recurring.
 */
@RestController
@RequestMapping("/payslips")
@CrossOrigin
@PreAuthorize("hasAuthority('${AuthConstants.SCOPE_USER}')")
@Tag(name = "Payslips", description = "Monthly payslips recorded on the user's behalf")
class PayslipController(
    private val payslipService: PayslipService,
    private val payslipSettlement: PayslipSettlement
) {
    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "List the caller's payslips",
        description = "Payslips in the caller's portfolios, newest trade date first, totals derived from the legs."
    )
    fun list(): PayslipsResponse = PayslipsResponse(payslipService.list())

    @PostMapping(
        produces = [MediaType.APPLICATION_JSON_VALUE],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Record a payslip",
        description = """
            Records the payslip's legs in the cash asset's currency under a new batch; the pay date
            is the trade date. 400 for grossSalary <= 0, a negative amount, or a cash or CPF asset
            the caller cannot use.
        """
    )
    fun create(
        @RequestBody request: PayslipRequest
    ): PayslipResponse = PayslipResponse(payslipService.create(request))

    @GetMapping(value = [PAYSLIP], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Get one payslip", description = "404 when there is none or it is another user's.")
    fun find(
        @PathVariable batch: String,
        @PathVariable @DateTimeFormat(pattern = DateUtils.FORMAT) payDate: LocalDate
    ): PayslipResponse = PayslipResponse(payslipService.find(PayslipKey(batch, payDate)))

    @PutMapping(
        value = [PAYSLIP],
        produces = [MediaType.APPLICATION_JSON_VALUE],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    @Operation(
        summary = "Amend a payslip",
        description = """
            Replaces every leg atomically, keeping the batch and pay date. The trade date and
            portfolio may change; both the old and new portfolio are recalculated.
        """
    )
    fun amend(
        @PathVariable batch: String,
        @PathVariable @DateTimeFormat(pattern = DateUtils.FORMAT) payDate: LocalDate,
        @RequestBody request: PayslipRequest
    ): PayslipResponse = PayslipResponse(payslipService.amend(PayslipKey(batch, payDate), request))

    @PostMapping(value = [PAYSLIP + "/settle"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Settle a proposed payslip",
        description = """
            Settles every leg; returns the payslip, now SETTLED. An already settled payslip is
            returned unchanged. 400 when a leg cannot settle yet, such as a future trade date.
        """
    )
    fun settle(
        @PathVariable batch: String,
        @PathVariable @DateTimeFormat(pattern = DateUtils.FORMAT) payDate: LocalDate
    ): PayslipResponse = PayslipResponse(payslipSettlement.settle(PayslipKey(batch, payDate)))

    @DeleteMapping(value = [PAYSLIP], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Delete a payslip", description = "Deletes every leg; returns the deleted transaction ids.")
    fun delete(
        @PathVariable batch: String,
        @PathVariable @DateTimeFormat(pattern = DateUtils.FORMAT) payDate: LocalDate
    ): PayslipDeleteResponse = PayslipDeleteResponse(payslipService.delete(PayslipKey(batch, payDate)))

    companion object {
        private const val PAYSLIP = "/{batch}/{payDate}"
    }
}