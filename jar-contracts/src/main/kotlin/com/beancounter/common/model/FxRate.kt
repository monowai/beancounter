package com.beancounter.common.model

import com.beancounter.common.utils.DateUtils
import com.fasterxml.jackson.annotation.JsonFormat
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.Transient
import jakarta.persistence.UniqueConstraint
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Representation of an FX Rate on a given date from a specific provider.
 *
 * @param rateDate in an answer, the day the rate is from: [date] is the day asked for, and a day without a rate of
 *   its own is answered with the last one before it. Null for a stored rate, which is from its [date].
 */
@Entity
@Table(uniqueConstraints = [UniqueConstraint(columnNames = ["from_id", "to_id", "date", "provider"])])
data class FxRate(
    @ManyToOne
    @JoinColumn(name = "from_id")
    val from: Currency,
    @ManyToOne
    @JoinColumn(name = "to_id")
    val to: Currency = from,
    @Column(
        precision = 15,
        scale = 6
    ) val rate: BigDecimal = BigDecimal.ONE,
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = DateUtils.FORMAT
    )
    val date: LocalDate = LocalDate.now(),
    val provider: String = "FRANKFURTER",
    @Id val id: String = "${from.code}-${to.code}-$date-$provider",
    @Transient
    @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = DateUtils.FORMAT
    )
    val rateDate: LocalDate? = null
)