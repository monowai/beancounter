package com.beancounter.marketdata.trn

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.SystemUser
import org.springframework.stereotype.Component

/**
 * Keeps an upload from being recorded twice. Its transactions carry the caller reference
 * `<provider> / <upload id> / <id of the user who recorded it>:<row>`: a caller reference is
 * unique across all users, so without the user two of them could collide.
 */
@Component
class RecordedUploads(
    private val trnRepository: TrnRepository
) {
    /**
     * The repository query spans every user, so the match is narrowed to the caller here:
     * someone else's upload id must neither block this one nor reveal that it exists, even
     * when they recorded it into a portfolio the caller owns and shares with them.
     *
     * @throws BusinessException if [owner] has already recorded [uploadId]
     */
    fun refuseRecorded(
        provider: String,
        uploadId: String,
        owner: SystemUser
    ) {
        val recorded =
            trnRepository
                .findByCallerRefProviderAndCallerRefBatch(provider, uploadId)
                // Found by its caller reference, so every row carries one.
                .any { checkNotNull(it.callerRef).callerId.startsWith(recordedBy(owner)) }
        if (recorded) throw BusinessException("Upload $uploadId is already recorded")
    }

    companion object {
        /** The prefix of the caller id of every row [owner] records. */
        fun recordedBy(owner: SystemUser): String = "${owner.id}:"
    }
}