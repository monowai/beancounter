package com.beancounter.common.model

/** How a payslip's CPF figures were set. Stored on its CPF legs; NONE is never stored. */
enum class CpfSource {
    /** Calculated by svc-retire from the gross, the pay date and the owner's date of birth. */
    CALCULATED,

    /** Keyed by the user, for example to match the employer's figures. */
    KEYED,

    /** The payslip carries no CPF. */
    NONE
}