package com.beancounter.common.model

import com.beancounter.common.utils.KeyGenUtils
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint

/**
 * A bank or fund manager that holds assets a user values themselves.
 * Each user defines their own, to group those assets.
 */
@Entity
@Table(
    uniqueConstraints = [
        UniqueConstraint(name = "uk_institution_owner_name", columnNames = ["owner_id", "name"])
    ]
)
data class Institution(
    @Id
    var id: String = KeyGenUtils().id,
    val name: String,
    @ManyToOne
    val owner: SystemUser
)