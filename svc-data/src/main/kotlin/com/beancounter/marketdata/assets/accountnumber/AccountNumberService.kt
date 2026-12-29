package com.beancounter.marketdata.assets.accountnumber

import com.beancounter.common.exception.BusinessException
import com.beancounter.marketdata.assets.AssetAccessControl
import com.beancounter.marketdata.registration.SystemUserService
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

/** The numbers of the caller's own accounts. Never logged. */
@Service
@Transactional
class AccountNumberService(
    private val accountNumbers: AssetAccountNumberRepository,
    private val accessControl: AssetAccessControl,
    private val systemUserService: SystemUserService
) {
    /** Each of the caller's assets that has a number, by asset id. */
    fun mine(): Map<String, String> =
        accountNumbers
            .findByOwnerId(systemUserService.getOrThrow().id)
            .associate { it.assetId to it.accountNumber }

    /** Keeps [accountNumber] for the caller's [assetId]; a blank one takes it off. */
    fun save(
        assetId: String,
        accountNumber: String
    ) {
        accessControl.verifyOwnership(assetId)
        val number = accountNumber.trim()
        if (number.isEmpty()) {
            accountNumbers.deleteById(assetId)
            return
        }
        if (number.length > AssetAccountNumber.MAX_LENGTH || !PRINTED.matches(number)) {
            throw BusinessException("An account number is letters, digits, spaces and dashes")
        }
        accountNumbers.save(AssetAccountNumber(assetId, number))
    }

    private companion object {
        val PRINTED = Regex("""[A-Za-z\d][A-Za-z\d -]*""")
    }
}