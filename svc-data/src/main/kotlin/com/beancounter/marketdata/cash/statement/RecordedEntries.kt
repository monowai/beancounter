package com.beancounter.marketdata.cash.statement

import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.portfolio.PortfolioAccessControl
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.RecordedUploads
import com.beancounter.marketdata.trn.TrnChangeEffects
import com.beancounter.marketdata.trn.TrnRepository
import org.springframework.stereotype.Component

/** The transactions the caller's bank statements recorded, by the caller reference they carry. */
@Component
class RecordedEntries(
    private val portfolioAccessControl: PortfolioAccessControl,
    private val systemUserService: SystemUserService,
    private val recordedUploads: RecordedUploads,
    private val trnRepository: TrnRepository,
    private val trnChangeEffects: TrnChangeEffects
) {
    /** Those the caller recorded as [batch] of [provider]. */
    fun of(
        provider: String,
        batch: String
    ): List<Trn> = recordedUploads.recorded(provider, batch, systemUserService.getOrThrow())

    /**
     * The lines [uploadIds] posted to [cashAssetId] in [portfolio], but for one the user has made
     * something else since.
     */
    fun postedLines(
        uploadIds: List<String>,
        portfolio: Portfolio,
        cashAssetId: String
    ): List<Trn> =
        uploadIds.distinct().flatMap { of(StatementCommitService.PROVIDER, it) }.filter {
            it.portfolio.id == portfolio.id && it.asset.id == cashAssetId && it.trnType in POSTED_AS
        }

    /** What the caller id of each entry the caller records starts with. */
    fun recordedBy(): String = RecordedUploads.recordedBy(systemUserService.getOrThrow())

    /** Deletes [trns], of any portfolio the caller can write, and clears what was worked out from them. */
    fun delete(trns: List<Trn>) {
        if (trns.isEmpty()) return
        if (!trns.map { it.portfolio }.distinctBy { it.id }.all(portfolioAccessControl::canWrite)) {
            throw ForbiddenException("You cannot change this statement's entries")
        }
        trnRepository.deleteAll(trns)
        trns.groupBy { it.portfolio.id }.forEach { (id, gone) -> trnChangeEffects.invalidate(id, gone, emptyList()) }
    }

    private companion object {
        /** What [StatementCommitService] posts a line as. */
        val POSTED_AS = setOf(TrnType.DEPOSIT, TrnType.WITHDRAWAL)
    }
}