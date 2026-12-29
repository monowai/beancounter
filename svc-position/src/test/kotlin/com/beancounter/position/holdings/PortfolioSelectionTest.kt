package com.beancounter.position.holdings

import com.beancounter.client.services.PortfolioServiceClient
import com.beancounter.common.contracts.PortfoliosResponse
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.exception.ForbiddenException
import com.beancounter.common.exception.NotFoundException
import com.beancounter.common.exception.SystemException
import com.beancounter.common.model.Portfolio
import com.beancounter.position.utils.TestHelpers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class PortfolioSelectionTest {
    @Test
    fun `codes drop blank entries the way ids do`() {
        val named = TestHelpers.createTestPortfolio("named")
        val blankCode = TestHelpers.createTestPortfolio("blank").copy(code = "")
        val client: PortfolioServiceClient = mock()
        whenever(client.portfolios).thenReturn(PortfoliosResponse(listOf(named, blankCode)))

        val selected = PortfolioSelection(codes = "${named.code}, ,").resolve(client)

        assertThat(selected).containsExactly(named)
    }

    @Test
    fun `ids skip a portfolio the caller cannot see`() {
        val visible = TestHelpers.createTestPortfolio("visible")
        val client = listing()
        whenever(client.getPortfolioById(visible.id)).thenReturn(visible)
        whenever(client.getPortfolioById("hidden")).thenThrow(NotFoundException("not found"))

        val selected = PortfolioSelection(ids = "${visible.id},hidden").resolve(client)

        assertThat(selected).containsExactly(visible)
    }

    @Test
    fun `ids of the caller's own portfolios are read once, in the order named`() {
        val first = TestHelpers.createTestPortfolio("first")
        val second = TestHelpers.createTestPortfolio("second")
        val client = listing(first, TestHelpers.createTestPortfolio("other"), second)

        val selected = PortfolioSelection(ids = "${second.id},${first.id}").resolve(client)

        assertThat(selected).containsExactly(second, first)
        verify(client, never()).getPortfolioById(any())
    }

    @Test
    fun `only the ids missing from the caller's own list are read by id`() {
        val own = TestHelpers.createTestPortfolio("own")
        val shared = TestHelpers.createTestPortfolio("shared")
        val client = listing(own)
        whenever(client.getPortfolioById(shared.id)).thenReturn(shared)
        whenever(client.getPortfolioById("unknown")).thenThrow(NotFoundException("not found"))
        whenever(client.getPortfolioById("refused")).thenThrow(BusinessException("refused"))

        val selected = PortfolioSelection(ids = "unknown,${shared.id},refused,${own.id}").resolve(client)

        assertThat(selected).containsExactly(shared, own)
        verify(client, never()).getPortfolioById(own.id)
    }

    @Test
    fun `a caller with no list of their own still reads by id`() {
        val planned = listOf("a", "b").map { TestHelpers.createTestPortfolio(it) }
        val client: PortfolioServiceClient = mock()
        whenever(client.portfolios).thenThrow(NotFoundException("no such user"))
        planned.forEach { whenever(client.getPortfolioById(it.id)).thenReturn(it) }

        val selected = PortfolioSelection(ids = planned.joinToString(",") { it.id }).resolve(client)

        assertThat(selected).containsExactlyElementsOf(planned)
    }

    @Test
    fun `one id is read by itself`() {
        val portfolio = TestHelpers.createTestPortfolio("one")
        val client: PortfolioServiceClient = mock()
        whenever(client.getPortfolioById(portfolio.id)).thenReturn(portfolio)

        assertThat(PortfolioSelection(ids = portfolio.id).resolve(client)).containsExactly(portfolio)

        verify(client, never()).portfolios
    }

    @Test
    fun `a failure to reach svc-data or an auth failure is not taken for a missing portfolio`() {
        val listFails: PortfolioServiceClient = mock()
        whenever(listFails.portfolios).thenThrow(SystemException("down"))
        val readFails = listing()
        whenever(readFails.getPortfolioById("a")).thenThrow(ForbiddenException("not allowed"))

        assertThatThrownBy { PortfolioSelection(ids = "a,b").resolve(listFails) }
            .isInstanceOf(SystemException::class.java)
        assertThatThrownBy { PortfolioSelection(ids = "a,b").resolve(readFails) }
            .isInstanceOf(ForbiddenException::class.java)
    }

    private fun listing(vararg own: Portfolio): PortfolioServiceClient =
        mock<PortfolioServiceClient>().also { whenever(it.portfolios).thenReturn(PortfoliosResponse(own.toList())) }

    @Test
    fun `an id named twice is one portfolio`() {
        val own = TestHelpers.createTestPortfolio("own")
        val other = TestHelpers.createTestPortfolio("other")

        val selected = PortfolioSelection(ids = "${own.id},${other.id}, ${own.id}").resolve(listing(own, other))

        assertThat(selected).containsExactly(own, other)
    }
}