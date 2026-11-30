package com.beancounter.marketdata.portfolio

import com.beancounter.common.model.Currency
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareAccessLevel
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.registration.SystemUserService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.Optional

/** Write access: the owner, or an ACTIVE share at FULL level; a VIEW share can only read. */
class PortfolioAccessControlTest {
    private val systemUserService = mock<SystemUserService>()
    private val portfolioShareRepository = mock<PortfolioShareRepository>()
    private val accessControl = PortfolioAccessControl(systemUserService, portfolioShareRepository)
    private val owner = SystemUser("owner")
    private val adviser = SystemUser("adviser")
    private val portfolio = Portfolio("pf", currency = Currency("SGD"), base = Currency("USD"), owner = owner)

    private fun sharedAs(
        level: ShareAccessLevel?,
        status: ShareStatus = ShareStatus.ACTIVE
    ) {
        whenever(systemUserService.getOrThrow()).thenReturn(adviser)
        val share =
            level?.let {
                PortfolioShare(
                    portfolio = portfolio,
                    sharedWith = adviser,
                    accessLevel = it,
                    status = status,
                    createdBy = owner
                )
            }
        whenever(portfolioShareRepository.findByPortfolioAndSharedWith(portfolio, adviser))
            .thenReturn(Optional.ofNullable(share))
    }

    @Test
    fun `should let the owner write`() {
        whenever(systemUserService.getOrThrow()).thenReturn(owner)

        assertThat(accessControl.canWrite(portfolio)).isTrue()
    }

    @Test
    fun `should let an active full share write`() {
        sharedAs(ShareAccessLevel.FULL)

        assertThat(accessControl.canWrite(portfolio)).isTrue()
    }

    @Test
    fun `should let a view share read but not write`() {
        sharedAs(ShareAccessLevel.VIEW)

        assertThat(accessControl.canView(portfolio)).isTrue()
        assertThat(accessControl.canWrite(portfolio)).isFalse()
    }

    @Test
    fun `should refuse a full share that is not active and a user with no share`() {
        sharedAs(ShareAccessLevel.FULL, ShareStatus.PENDING_CLIENT_INVITE)
        assertThat(accessControl.canWrite(portfolio)).isFalse()

        sharedAs(null)
        assertThat(accessControl.canWrite(portfolio)).isFalse()
    }
}