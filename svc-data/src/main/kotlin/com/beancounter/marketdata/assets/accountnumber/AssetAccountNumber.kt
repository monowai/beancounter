package com.beancounter.marketdata.assets.accountnumber

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository

/**
 * The bank's own number for the private account [assetId], as the owner or their statement gives
 * it. Its owner alone reads it, so it is on neither the asset nor its config, which others can
 * read. Not a data class: its number must not be in a `toString`.
 */
@Entity
@Table(name = "asset_account_number")
class AssetAccountNumber(
    @Id
    val assetId: String,
    @Column(nullable = false, length = MAX_LENGTH)
    val accountNumber: String
) {
    companion object {
        /** Longer than an IBAN printed in groups. */
        const val MAX_LENGTH = 40
    }
}

interface AssetAccountNumberRepository : CrudRepository<AssetAccountNumber, String> {
    @Query(
        "SELECT n FROM AssetAccountNumber n JOIN Asset a ON n.assetId = a.id " +
            "WHERE a.systemUser.id = :ownerId"
    )
    fun findByOwnerId(ownerId: String): List<AssetAccountNumber>
}