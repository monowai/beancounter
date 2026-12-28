package com.beancounter.common.contracts

import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

/** A share split: from [date], its ex-date, each share is [factor] shares. */
data class SplitEvent(
    @param:JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
    val date: LocalDate,
    val factor: BigDecimal
)
