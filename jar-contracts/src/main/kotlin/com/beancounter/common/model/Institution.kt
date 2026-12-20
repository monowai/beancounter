package com.beancounter.common.model

import com.beancounter.common.utils.KeyGenUtils
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint

/**
 * A bank or fund manager that holds assets a user values themselves. One with no [owner]
 * is shared: every user may pick it and only an admin maintains it. One with an owner is
 * private to that user and never shown to another. [countryCode] is the ISO 3166 alpha-2
 * country it is in, upper case; null only for a row made before every institution had one.
 * A name is unique per owner and country.
 */
@Entity
@Table(
    uniqueConstraints = [
        UniqueConstraint(
            name = "uk_institution_owner_name_country",
            columnNames = ["owner_id", "name", "country_code"]
        )
    ]
)
data class Institution(
    @Id
    var id: String = KeyGenUtils().id,
    val name: String,
    @ManyToOne
    val owner: SystemUser? = null,
    @Column(length = 2)
    val countryCode: String? = null
)