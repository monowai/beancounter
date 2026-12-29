package com.beancounter.marketdata.assets

import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.model.Asset
import com.beancounter.common.model.Market
import com.beancounter.common.model.Portfolio
import com.beancounter.common.model.PortfolioShare
import com.beancounter.common.model.ShareStatus
import com.beancounter.common.model.SystemUser
import com.beancounter.marketdata.portfolio.PortfolioShareRepository
import com.beancounter.marketdata.registration.SystemUserService
import com.beancounter.marketdata.trn.TrnRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder

/** Who may read a private asset by its code, and who may name its owner. */
internal class AssetAccessControlTest {
    private val owner = SystemUser(id = "owner")
    private val viewer = SystemUser(id = "viewer")
    private val asset = Asset(code = "owner.SAVINGS", id = "savings", market = Market("PRIVATE"), systemUser = owner)

    private val systemUserService = mock<SystemUserService>()
    private val trnRepository = mock<TrnRepository>()
    private val portfolioShareRepository = mock<PortfolioShareRepository>()
    private val access = AssetAccessControl(mock(), systemUserService, trnRepository, portfolioShareRepository)

    @BeforeEach
    fun `sign the viewer in`() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("viewer", "")
        whenever(systemUserService.getActiveUser()).thenReturn(viewer)
        whenever(systemUserService.getOrThrow()).thenReturn(viewer)
        whenever(portfolioShareRepository.findBySharedWithAndStatus(viewer, ShareStatus.ACTIVE)).thenReturn(emptyList())
    }

    @AfterEach
    fun `sign out`() = SecurityContextHolder.clearContext()

    @Test
    fun `should not let a user read another's asset`() {
        assertThat(access.mayRead(asset)).isFalse()
    }

    @Test
    fun `should not let a caller who is not registered read a user's asset`() {
        whenever(systemUserService.getActiveUser()).thenReturn(null)

        assertThat(access.mayRead(asset)).isFalse()
    }

    private fun `share a portfolio holding the asset`(by: SystemUser) {
        val share = mock<PortfolioShare>()
        whenever(share.portfolio).thenReturn(Portfolio(id = "shared", owner = by))
        whenever(portfolioShareRepository.findBySharedWithAndStatus(viewer, ShareStatus.ACTIVE))
            .thenReturn(listOf(share))
        whenever(trnRepository.findDistinctAssetIdsByPortfolioIds(any())).thenReturn(listOf(asset.id))
    }

    @Test
    fun `should let a user read an asset of a portfolio its owner shares with them`() {
        `share a portfolio holding the asset`(by = owner)

        assertThat(access.mayRead(asset)).isTrue()
        assertThat(access.isPublicOrOwn(asset)).isFalse()
    }

    @Test
    fun `should not let a user read an asset someone else recorded in a portfolio they share`() {
        `share a portfolio holding the asset`(by = SystemUser(id = "accomplice"))

        assertThat(access.mayRead(asset)).isFalse()
    }

    @Test
    fun `should let a service or work without a caller read any asset`() {
        whenever(systemUserService.isServiceAccount()).thenReturn(true)
        assertThat(access.mayRead(asset)).isTrue()

        SecurityContextHolder.clearContext()
        whenever(systemUserService.isServiceAccount()).thenReturn(false)
        assertThat(access.mayRead(asset)).isTrue()
    }

    @Test
    fun `should let only a service name another user as the owner`() {
        assertThatThrownBy { access.verifyOwnerNamed(owner.id) }.isInstanceOf(ForbiddenException::class.java)
        assertThatCode { access.verifyOwnerNamed(viewer.id) }.doesNotThrowAnyException()

        whenever(systemUserService.isServiceAccount()).thenReturn(true)
        assertThatCode { access.verifyOwnerNamed(owner.id) }.doesNotThrowAnyException()
    }
}