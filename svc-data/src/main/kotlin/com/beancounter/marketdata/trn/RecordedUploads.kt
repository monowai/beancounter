package com.beancounter.marketdata.trn

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.model.SystemUser
import com.beancounter.common.model.Trn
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
     * The transactions [owner] recorded from [uploadId]. The repository query spans every user, so
     * the match is narrowed to the owner here: someone else's upload id must neither block this one
     * nor reveal that it exists, even when they recorded it into a portfolio the owner shares with them.
     */
    fun recorded(
        provider: String,
        uploadId: String,
        owner: SystemUser
    ): List<Trn> {
        val recordedBy = recordedBy(owner)
        return trnRepository
            .findByCallerRefProviderAndCallerRefBatch(provider, uploadId)
            // Found by its caller reference, so every row carries one.
            .filter { checkNotNull(it.callerRef).callerId.startsWith(recordedBy) }
    }

    /**
     * @throws BusinessException if [owner] has already recorded [uploadId]
     */
    fun refuseRecorded(
        provider: String,
        uploadId: String,
        owner: SystemUser
    ) {
        if (recorded(provider, uploadId, owner).isNotEmpty()) {
            throw BusinessException("Upload $uploadId is already recorded")
        }
    }

    companion object {
        /** The prefix of the caller id of every row [owner] records. */
        fun recordedBy(owner: SystemUser): String = "${owner.id}:"
    }
}